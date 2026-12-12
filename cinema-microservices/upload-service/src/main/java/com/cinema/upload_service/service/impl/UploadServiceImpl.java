package com.cinema.upload_service.service.impl;

import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.http.RequestAuthUtils;
import com.cinema.upload_service.config.UploadProperties;
import com.cinema.upload_service.dto.request.CreateVideoUploadSessionRequest;
import com.cinema.upload_service.dto.response.UploadFileResponse;
import com.cinema.upload_service.dto.response.UploadFilesData;
import com.cinema.upload_service.dto.response.UploadVideoCompleteData;
import com.cinema.upload_service.dto.response.VideoChunkUploadData;
import com.cinema.upload_service.dto.response.VideoUploadSessionData;
import com.cinema.upload_service.dto.response.VideoUploadSessionStatusData;
import com.cinema.upload_service.entity.StoredFile;
import com.cinema.upload_service.entity.VideoUploadChunk;
import com.cinema.upload_service.entity.VideoUploadSession;
import com.cinema.upload_service.entity.enums.MediaType;
import com.cinema.upload_service.entity.enums.StoredFileStatus;
import com.cinema.upload_service.entity.enums.VideoUploadSessionStatus;
import com.cinema.upload_service.repository.StoredFileRepository;
import com.cinema.upload_service.repository.VideoUploadChunkRepository;
import com.cinema.upload_service.repository.VideoUploadSessionRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class UploadServiceImpl implements com.cinema.upload_service.service.UploadService {

    private static final Set<String> IMAGE_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp", "gif");
    private static final String ASSEMBLED_VIDEO = "assembled.part";
    private static final Set<String> VIDEO_EXTENSIONS = Set.of("mp4", "mov", "avi", "mkv");

    private final UploadProperties uploadProperties;
    private final StoredFileRepository storedFileRepository;
    private final VideoUploadSessionRepository videoUploadSessionRepository;
    private final VideoUploadChunkRepository videoUploadChunkRepository;
    private final EntityManager entityManager;
    private final TransactionOperations transactions;

    @Override
    @Transactional
    public UploadFilesData uploadImages(MultipartFile[] files, HttpServletRequest request) {
        UUID ownerUserId = RequestAuthUtils.resolveOptionalUserId(request);
        validateImageBatch(files);

        List<Path> writtenFiles = new ArrayList<>();
        try {
            ensureDirectory(Paths.get(uploadProperties.getPublicRoot()));

            List<StoredFile> storedFiles = new ArrayList<>();
            for (MultipartFile file : files) {
                validateImageFile(file);
                StoredFile storedFile = buildStoredFile(ownerUserId, file, MediaType.IMAGE, request);
                Path targetPath = Paths.get(storedFile.getAbsolutePath());
                ensureDirectory(targetPath.getParent());
                try (InputStream inputStream = file.getInputStream()) {
                    Files.copy(inputStream, targetPath, StandardCopyOption.REPLACE_EXISTING);
                }
                writtenFiles.add(targetPath);
                storedFiles.add(storedFile);
            }

            List<StoredFile> savedFiles = storedFileRepository.saveAll(storedFiles);
            return new UploadFilesData(savedFiles.stream()
                    .map(this::toUploadFileResponse)
                    .toList());
        } catch (IOException ex) {
            cleanupFiles(writtenFiles);
            log.error("Failed to upload image batch", ex);
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        } catch (RuntimeException ex) {
            cleanupFiles(writtenFiles);
            throw ex;
        }
    }

    @Override
    @Transactional
    public VideoUploadSessionData createVideoSession(
            CreateVideoUploadSessionRequest requestBody,
            HttpServletRequest request) {
        UUID ownerUserId = RequestAuthUtils.resolveOptionalUserId(request);
        validateVideoSessionRequest(requestBody);

        UUID sessionId = UUID.randomUUID();
        Path sessionDir = Paths.get(uploadProperties.getTempRoot()).resolve(sessionId.toString());
        ensureDirectory(sessionDir.getParent());
        reserveVideoCapacity(ownerUserId, requestBody.getSize(), sessionDir.getParent());
        ensureDirectory(sessionDir);

        long chunkSize = uploadProperties.getVideoChunkSize().toBytes();
        int totalChunks = (int) Math.ceil((double) requestBody.getSize() / chunkSize);
        try {
            Files.createFile(sessionDir.resolve(ASSEMBLED_VIDEO));
        } catch (IOException ex) {
            log.error("Failed to initialize video file sessionId={}", sessionId, ex);
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        }

        VideoUploadSession session = VideoUploadSession.builder()
                .id(sessionId)
                .ownerUserId(ownerUserId)
                .originalFileName(requestBody.getOriginalFileName())
                .contentType(normalizeContentType(requestBody.getContentType()))
                .declaredSize(requestBody.getSize())
                .chunkSize(chunkSize)
                .totalChunks(totalChunks)
                .uploadedChunks(0)
                .tempDir(sessionDir.toString())
                .status(VideoUploadSessionStatus.INITIATED)
                .expiresAt(LocalDateTime.now().plusMinutes(uploadProperties.getVideoSessionTtlMinutes()))
                .createdAt(LocalDateTime.now())
                .build();
        videoUploadSessionRepository.save(session);

        return new VideoUploadSessionData(
                sessionId.toString(),
                chunkSize,
                session.getExpiresAt());
    }

    @Override
    public VideoChunkUploadData uploadVideoChunk(UUID sessionId, int chunkIndex, HttpServletRequest request) {
        VideoUploadSession session = requireVideoSession(sessionId, request);
        validateVideoSessionActive(session);
        validateChunkIndex(session, chunkIndex);

        long contentLength = request.getContentLengthLong();
        long maxChunkSize = session.getChunkSize();
        if (contentLength > maxChunkSize) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
        }

        Path sessionDir = Paths.get(session.getTempDir());
        ensureDirectory(sessionDir);
        Path chunkPath = sessionDir.resolve(chunkIndex + ".part");

        Path stagedChunk = null;
        long receiveStarted = System.nanoTime();
        MessageDigest digest = sha256();
        try (InputStream input = new DigestInputStream(request.getInputStream(), digest)) {
            Path assembled = sessionDir.resolve(ASSEMBLED_VIDEO);
            long copiedBytes;
            if (Files.exists(assembled)) {
                copiedBytes = streamPositionedChunk(session, chunkIndex, contentLength, input, assembled);
            } else {
                stagedChunk = Files.createTempFile(sessionDir, chunkIndex + "-", ".incoming");
                copiedBytes = Files.copy(input, stagedChunk, StandardCopyOption.REPLACE_EXISTING);
            }
            if (copiedBytes <= 0) {
                throw new BusinessException(ErrorCode.EMPTY_FILE);
            }
            if (copiedBytes > maxChunkSize) {
                throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
            }
            long receivedAt = System.nanoTime();

            String checksum = HexFormat.of().formatHex(digest.digest());
            Path receivedFile = stagedChunk;
            return transactions.execute(status -> recordReceivedChunk(session, chunkIndex, chunkPath,
                    receivedFile, copiedBytes, checksum, receiveStarted, receivedAt));
        } catch (IOException ex) {
            log.error("Failed to upload video chunk sessionId={} chunkIndex={}", sessionId, chunkIndex, ex);
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        } finally {
            if (stagedChunk != null) {
                deleteFileQuietly(stagedChunk);
            }
        }
    }

    private VideoChunkUploadData recordReceivedChunk(VideoUploadSession session, int chunkIndex, Path chunkPath,
            Path stagedChunk, long copiedBytes, String checksum, long receiveStarted, long receivedAt) {
        UUID sessionId = session.getId();
        VideoUploadSession current = videoUploadSessionRepository.findById(sessionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.VIDEO_UPLOAD_SESSION_NOT_FOUND));
        entityManager.refresh(current, LockModeType.PESSIMISTIC_WRITE);
        validateVideoSessionActive(current);
        var chunkId = new VideoUploadChunk.VideoUploadChunkId(sessionId, chunkIndex);
        var existing = videoUploadChunkRepository.findById(chunkId).orElse(null);
        if (existing != null && existing.isReceived()) {
            if (!Objects.equals(existing.getChunkSize(), copiedBytes)
                    || (existing.getChecksum() != null && !existing.getChecksum().equals(checksum))) {
                throw new BusinessException(ErrorCode.VIDEO_UPLOAD_SESSION_INVALID_STATE);
            }
            int uploaded = current.getUploadedChunks();
            return new VideoChunkUploadData(sessionId.toString(), chunkIndex, copiedBytes, uploaded,
                    current.getTotalChunks(), calculateProgress(uploaded, current.getTotalChunks()));
        }
        if (stagedChunk != null) {
            try {
                Files.move(stagedChunk, chunkPath, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                log.error("Failed to publish chunk sessionId={} index={}", sessionId, chunkIndex, ex);
                throw new BusinessException(ErrorCode.UPLOAD_FAILED);
            }
        }
        videoUploadChunkRepository.save(VideoUploadChunk.builder()
                .sessionId(sessionId).chunkIndex(chunkIndex).chunkSize(copiedBytes)
                .received(true).checksum(checksum).receivedAt(LocalDateTime.now()).build());
        int uploaded = (int) videoUploadChunkRepository.countBySessionIdAndReceivedTrue(sessionId);
        current.setUploadedChunks(uploaded);
        current.setStatus(VideoUploadSessionStatus.UPLOADING);
        videoUploadSessionRepository.save(current);
        log.info("Video chunk stored sessionId={} index={} bytes={} receiveAndWriteMs={} finalizeMs={}",
                sessionId, chunkIndex, copiedBytes, TimeUnit.NANOSECONDS.toMillis(receivedAt - receiveStarted),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - receivedAt));
        return new VideoChunkUploadData(sessionId.toString(), chunkIndex, copiedBytes, uploaded,
                current.getTotalChunks(), calculateProgress(uploaded, current.getTotalChunks()));
    }

    private void reserveVideoCapacity(UUID owner, long bytes, Path root) {
        // Serialize admissions across app processes, including the database commit.
        entityManager.createNativeQuery("select 1 from pg_advisory_xact_lock(68312491027)")
                .getSingleResult();
        var active = videoUploadSessionRepository.findByStatusInAndExpiresAtAfter(
                List.of(VideoUploadSessionStatus.INITIATED, VideoUploadSessionStatus.UPLOADING,
                        VideoUploadSessionStatus.COMPLETING), LocalDateTime.now());
        long reserved = active.stream().mapToLong(VideoUploadSession::getDeclaredSize).sum();
        if (active.size() >= uploadProperties.getVideoMaxSessions()
                || active.stream().anyMatch(session -> Objects.equals(owner, session.getOwnerUserId()))
                || bytes > uploadProperties.getVideoReservedCapacity().toBytes() - reserved) {
            throw new BusinessException(ErrorCode.VIDEO_UPLOAD_CAPACITY);
        }
        try {
            long free = Files.getFileStore(root).getUsableSpace();
            if (bytes > free - uploadProperties.getVideoDiskReserve().toBytes() - reserved) {
                throw new BusinessException(ErrorCode.VIDEO_UPLOAD_CAPACITY);
            }
        } catch (IOException ex) {
            log.error("Failed to read upload disk capacity", ex);
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        }
    }

    private long streamPositionedChunk(VideoUploadSession session, int chunkIndex, long contentLength,
            InputStream input, Path assembled) throws IOException {
        long offset = (long) chunkIndex * session.getChunkSize();
        long expectedBytes = Math.min(session.getChunkSize(), session.getDeclaredSize() - offset);
        if (expectedBytes <= 0 || (contentLength >= 0 && contentLength != expectedBytes)) {
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        }

        var chunkId = new VideoUploadChunk.VideoUploadChunkId(session.getId(), chunkIndex);
        if (videoUploadChunkRepository.existsById(chunkId)) {
            copyExactChunk(input, OutputStream.nullOutputStream(), expectedBytes);
        } else {
            try (FileChannel file = FileChannel.open(assembled, StandardOpenOption.WRITE)) {
                file.position(offset);
                copyExactChunk(input, Channels.newOutputStream(file), expectedBytes);
            }
        }
        return expectedBytes;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private void copyExactChunk(InputStream input, OutputStream output, long expectedBytes) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long remaining = expectedBytes;
        long started = System.nanoTime();
        long bytesPerSecond = uploadProperties.getVideoWriteRatePerStream().toBytes();
        while (remaining > 0) {
            int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) {
                throw new BusinessException(ErrorCode.UPLOAD_FAILED);
            }
            output.write(buffer, 0, count);
            remaining -= count;
            if (bytesPerSecond > 0) {
                long expectedNanos = (long) ((expectedBytes - remaining) * 1_000_000_000d / bytesPerSecond);
                long waitNanos = expectedNanos - (System.nanoTime() - started);
                if (waitNanos > 0) {
                    try {
                        TimeUnit.NANOSECONDS.sleep(waitNanos);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Upload interrupted", ex);
                    }
                }
            }
        }
        if (input.read() != -1) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public VideoUploadSessionStatusData getVideoSessionStatus(UUID sessionId, HttpServletRequest request) {
        VideoUploadSession session = requireVideoSession(sessionId, request);
        List<Integer> receivedChunks = videoUploadChunkRepository.findBySessionIdOrderByChunkIndexAsc(sessionId)
                .stream()
                .filter(VideoUploadChunk::isReceived)
                .map(VideoUploadChunk::getChunkIndex)
                .toList();

        return new VideoUploadSessionStatusData(
                session.getId().toString(),
                session.getStatus().name(),
                session.getUploadedChunks(),
                session.getTotalChunks(),
                receivedChunks,
                session.getExpiresAt());
    }

    @Override
    @Transactional
    public UploadVideoCompleteData completeVideoUpload(UUID sessionId, HttpServletRequest request) {
        long completionStarted = System.nanoTime();
        VideoUploadSession session = requireVideoSession(sessionId, request);
        entityManager.refresh(session, LockModeType.PESSIMISTIC_WRITE);
        if (session.getStatus() == VideoUploadSessionStatus.READY && session.getStoredFileId() != null) {
            StoredFile existing = storedFileRepository.findById(session.getStoredFileId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.UPLOAD_FAILED));
            return new UploadVideoCompleteData(toUploadFileResponse(existing));
        }
        validateVideoSessionActive(session);

        List<VideoUploadChunk> chunks = videoUploadChunkRepository.findBySessionIdOrderByChunkIndexAsc(sessionId);
        if (chunks.size() != session.getTotalChunks()) {
            throw new BusinessException(ErrorCode.VIDEO_UPLOAD_INCOMPLETE);
        }

        session.setStatus(VideoUploadSessionStatus.COMPLETING);
        videoUploadSessionRepository.save(session);

        ensureDirectory(Paths.get(uploadProperties.getPublicRoot()));

        String extension = resolveExtension(session.getOriginalFileName(), MediaType.VIDEO);
        String objectKey = buildObjectKey(extension);
        Path finalPath = Paths.get(uploadProperties.getPublicRoot()).resolve(objectKey);
        ensureDirectory(finalPath.getParent());

        Path sessionDir = Paths.get(session.getTempDir());
        Path assembled = sessionDir.resolve(ASSEMBLED_VIDEO);
        boolean positionWritten = Files.exists(assembled);
        try {
            long mergedSize = 0L;
            for (int index = 0; index < chunks.size(); index++) {
                VideoUploadChunk chunk = chunks.get(index);
                if (!Objects.equals(chunk.getChunkIndex(), index) || !chunk.isReceived()) {
                    throw new BusinessException(ErrorCode.VIDEO_UPLOAD_INCOMPLETE);
                }
                if (positionWritten) {
                    long expectedSize = Math.min(session.getChunkSize(),
                            session.getDeclaredSize() - (long) index * session.getChunkSize());
                    if (!Objects.equals(chunk.getChunkSize(), expectedSize)) {
                        throw new BusinessException(ErrorCode.VIDEO_UPLOAD_INCOMPLETE);
                    }
                }
                mergedSize += chunk.getChunkSize();
            }
            if (!Objects.equals(mergedSize, session.getDeclaredSize())) {
                throw new BusinessException(ErrorCode.VIDEO_UPLOAD_INCOMPLETE);
            }
            if (positionWritten) {
                if (Files.size(assembled) != mergedSize) {
                    throw new BusinessException(ErrorCode.VIDEO_UPLOAD_INCOMPLETE);
                }
                publishAssembledVideo(assembled, finalPath);
            } else {
                mergeLegacyChunks(sessionDir, finalPath, chunks);
            }
            registerVideoCompletion(sessionDir, positionWritten ? assembled : null, finalPath);
            long mergedAt = System.nanoTime();

            StoredFile storedFile = StoredFile.builder()
                    .id(UUID.randomUUID())
                    .ownerUserId(session.getOwnerUserId())
                    .originalFileName(session.getOriginalFileName())
                    .contentType(session.getContentType())
                    .mediaType(MediaType.VIDEO)
                    .extension(extension)
                    .size(mergedSize)
                    .absolutePath(finalPath.toAbsolutePath().toString())
                    .objectKey(objectKey.replace('\\', '/'))
                    .publicUrl(buildPublicUrl(request, objectKey))
                    .status(StoredFileStatus.READY)
                    .createdAt(LocalDateTime.now())
                    .build();
            storedFileRepository.save(storedFile);

            session.setStoredFileId(storedFile.getId());
            session.setStatus(VideoUploadSessionStatus.READY);
            videoUploadSessionRepository.save(session);

            log.info("Video upload completed sessionId={} bytes={} mergeMs={} finalizeMs={}", sessionId, mergedSize,
                    TimeUnit.NANOSECONDS.toMillis(mergedAt - completionStarted),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - mergedAt));
            return new UploadVideoCompleteData(toUploadFileResponse(storedFile));
        } catch (IOException ex) {
            deleteFileQuietly(finalPath);
            session.setStatus(VideoUploadSessionStatus.FAILED);
            videoUploadSessionRepository.save(session);
            log.error("Failed to complete video upload sessionId={}", sessionId, ex);
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        }
    }

    @Override
    public void validateVideoUploadAccess(UUID sessionId, HttpServletRequest request) {
        validateVideoSessionActive(requireVideoSession(sessionId, request));
    }

    @Override
    @Transactional
    public void cancelVideoSession(UUID sessionId, HttpServletRequest request) {
        VideoUploadSession session = requireVideoSession(sessionId, request);
        entityManager.refresh(session, LockModeType.PESSIMISTIC_WRITE);
        if (session.getStatus() == VideoUploadSessionStatus.READY) {
            throw new BusinessException(ErrorCode.VIDEO_UPLOAD_SESSION_INVALID_STATE);
        }
        session.setStatus(VideoUploadSessionStatus.EXPIRED);
        videoUploadSessionRepository.save(session);
        videoUploadChunkRepository.deleteBySessionId(sessionId);
        Path tempDir = Paths.get(session.getTempDir());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                deleteDirectoryQuietly(tempDir);
            }
        });
    }

    private void publishAssembledVideo(Path assembled, Path finalPath) throws IOException {
        try {
            Files.move(assembled, finalPath, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(assembled, finalPath);
        }
    }

    private void mergeLegacyChunks(Path sessionDir, Path finalPath, List<VideoUploadChunk> chunks)
            throws IOException {
        try (FileChannel output = FileChannel.open(finalPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            for (VideoUploadChunk chunk : chunks) {
                Path part = sessionDir.resolve(chunk.getChunkIndex() + ".part");
                if (appendChunk(part, output) != chunk.getChunkSize()) {
                    throw new IOException("Legacy chunk size mismatch");
                }
            }
        }
    }

    private void registerVideoCompletion(Path sessionDir, Path assembled, Path finalPath) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            deleteDirectoryQuietly(sessionDir);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    deleteDirectoryQuietly(sessionDir);
                } else if (status == STATUS_ROLLED_BACK && assembled != null) {
                    try {
                        publishAssembledVideo(finalPath, assembled);
                    } catch (IOException ex) {
                        log.error("Failed to restore staged video {}", assembled, ex);
                    }
                } else if (status == STATUS_ROLLED_BACK) {
                    deleteFileQuietly(finalPath);
                }
            }
        });
    }

    private long appendChunk(Path chunkPath, FileChannel output) throws IOException {
        try (FileChannel input = FileChannel.open(chunkPath, StandardOpenOption.READ)) {
            long size = input.size();
            long offset = 0;
            while (offset < size) {
                long transferred = input.transferTo(offset, size - offset, output);
                if (transferred == 0) {
                    input.position(offset);
                    return offset + Channels.newInputStream(input).transferTo(Channels.newOutputStream(output));
                }
                offset += transferred;
            }
            return offset;
        }
    }

    public void cleanupExpiredVideoSessions() {
        List<VideoUploadSessionStatus> cleanupStatuses = List.of(
                VideoUploadSessionStatus.INITIATED,
                VideoUploadSessionStatus.UPLOADING,
                VideoUploadSessionStatus.FAILED,
                VideoUploadSessionStatus.EXPIRED);
        List<VideoUploadSession> expiredSessions = videoUploadSessionRepository.findByStatusInAndExpiresAtBefore(
                cleanupStatuses,
                LocalDateTime.now());

        for (VideoUploadSession session : expiredSessions) {
            deleteDirectoryQuietly(Paths.get(session.getTempDir()));
            session.setStatus(VideoUploadSessionStatus.EXPIRED);
        }

        if (!expiredSessions.isEmpty()) {
            videoUploadSessionRepository.saveAll(expiredSessions);
        }
    }

    private void validateImageBatch(MultipartFile[] files) {
        if (files == null || files.length == 0) {
            throw new BusinessException(ErrorCode.EMPTY_FILE);
        }
        if (files.length > uploadProperties.getImageMaxFileCount()) {
            throw new BusinessException(ErrorCode.TOO_MANY_FILES);
        }
    }

    private void validateImageFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.EMPTY_FILE);
        }
        String contentType = normalizeContentType(file.getContentType());
        if (!uploadProperties.getAllowedImageContentTypes().contains(contentType)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE_UPLOAD);
        }
        if (file.getSize() > uploadProperties.getImageMaxSize().toBytes()) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
        }
        resolveExtension(file.getOriginalFilename(), MediaType.IMAGE);
    }

    private void validateVideoSessionRequest(CreateVideoUploadSessionRequest requestBody) {
        String contentType = normalizeContentType(requestBody.getContentType());
        if (!uploadProperties.getAllowedVideoContentTypes().contains(contentType)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE_UPLOAD);
        }
        if (requestBody.getSize() > uploadProperties.getVideoMaxSize().toBytes()) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
        }
        resolveExtension(requestBody.getOriginalFileName(), MediaType.VIDEO);
    }

    private StoredFile buildStoredFile(
            UUID ownerUserId,
            MultipartFile file,
            MediaType mediaType,
            HttpServletRequest request) {
        String extension = resolveExtension(file.getOriginalFilename(), mediaType);
        String objectKey = buildObjectKey(extension);
        Path targetPath = Paths.get(uploadProperties.getPublicRoot()).resolve(objectKey);

        return StoredFile.builder()
                .id(UUID.randomUUID())
                .ownerUserId(ownerUserId)
                .originalFileName(file.getOriginalFilename())
                .contentType(normalizeContentType(file.getContentType()))
                .mediaType(mediaType)
                .extension(extension)
                .size(file.getSize())
                .absolutePath(targetPath.toAbsolutePath().toString())
                .objectKey(objectKey.replace('\\', '/'))
                .publicUrl(buildPublicUrl(request, objectKey))
                .status(StoredFileStatus.READY)
                .createdAt(LocalDateTime.now())
                .build();
    }

    private UploadFileResponse toUploadFileResponse(StoredFile storedFile) {
        return new UploadFileResponse(
                storedFile.getId().toString(),
                storedFile.getOriginalFileName(),
                storedFile.getContentType(),
                storedFile.getMediaType().name(),
                storedFile.getSize(),
                storedFile.getPublicUrl());
    }

    private VideoUploadSession requireVideoSession(UUID sessionId, HttpServletRequest request) {
        return videoUploadSessionRepository.findById(sessionId)
                .filter(session -> Objects.equals(session.getOwnerUserId(), RequestAuthUtils.resolveOptionalUserId(request)))
                .orElseThrow(() -> new BusinessException(ErrorCode.VIDEO_UPLOAD_SESSION_NOT_FOUND));
    }

    private void validateVideoSessionActive(VideoUploadSession session) {
        if (session.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.VIDEO_UPLOAD_SESSION_EXPIRED);
        }
        if (session.getStatus() == VideoUploadSessionStatus.READY
                || session.getStatus() == VideoUploadSessionStatus.COMPLETING
                || session.getStatus() == VideoUploadSessionStatus.EXPIRED) {
            throw new BusinessException(ErrorCode.VIDEO_UPLOAD_SESSION_INVALID_STATE);
        }
    }

    private void validateChunkIndex(VideoUploadSession session, int chunkIndex) {
        if (chunkIndex < 0 || chunkIndex >= session.getTotalChunks()) {
            throw new BusinessException(ErrorCode.VIDEO_UPLOAD_CHUNK_OUT_OF_RANGE);
        }
    }

    private String resolveExtension(String originalFileName, MediaType mediaType) {
        String fileName = StringUtils.hasText(originalFileName) ? originalFileName.trim() : "";
        int lastDot = fileName.lastIndexOf('.');
        String extension = lastDot >= 0 ? fileName.substring(lastDot + 1).toLowerCase(Locale.ROOT) : "";
        Set<String> allowedExtensions = mediaType == MediaType.IMAGE ? IMAGE_EXTENSIONS : VIDEO_EXTENSIONS;
        if (!allowedExtensions.contains(extension)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE_UPLOAD);
        }
        return extension;
    }

    private String buildObjectKey(String extension) {
        LocalDate now = LocalDate.now();
        return Paths.get(
                String.valueOf(now.getYear()),
                String.format("%02d", now.getMonthValue()),
                UUID.randomUUID() + "." + extension)
                .toString();
    }

    private String buildPublicUrl(HttpServletRequest request, String objectKey) {
        String normalizedKey = objectKey.replace('\\', '/');
        return ServletUriComponentsBuilder.fromRequestUri(request)
                .replacePath("/media/" + normalizedKey)
                .replaceQuery(null)
                .build()
                .toUriString();
    }

    private String normalizeContentType(String contentType) {
        if (!StringUtils.hasText(contentType)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE_UPLOAD);
        }
        return contentType.trim().toLowerCase(Locale.ROOT);
    }

    private Double calculateProgress(int uploadedChunks, int totalChunks) {
        if (totalChunks <= 0) {
            return 0.0;
        }
        return Math.round((uploadedChunks * 10000.0) / totalChunks) / 100.0;
    }

    private void ensureDirectory(Path path) {
        try {
            Files.createDirectories(path);
        } catch (IOException ex) {
            log.error("Failed to create directory {}", path, ex);
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        }
    }

    private void cleanupFiles(List<Path> files) {
        files.stream()
                .sorted(Comparator.reverseOrder())
                .forEach(this::deleteFileQuietly);
    }

    private void deleteFileQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            log.warn("Failed to delete file {}", path, ex);
        }
    }

    private void deleteDirectoryQuietly(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (DirectoryNotEmptyException ex) {
                            log.warn("Directory {} not empty during cleanup", path, ex);
                        } catch (IOException ex) {
                            log.warn("Failed to delete path {}", path, ex);
                        }
                    });
        } catch (IOException ex) {
            log.warn("Failed to walk cleanup directory {}", root, ex);
        }
    }
}
