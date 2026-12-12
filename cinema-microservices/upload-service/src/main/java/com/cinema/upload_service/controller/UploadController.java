package com.cinema.upload_service.controller;

import com.cinema.controller.BaseController;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.http.RequestAuthUtils;
import com.cinema.upload_service.service.VideoUploadAdmission;
import com.cinema.dto.response.APIResponse;
import com.cinema.upload_service.dto.request.CreateVideoUploadSessionRequest;
import com.cinema.upload_service.dto.response.UploadFilesData;
import com.cinema.upload_service.dto.response.UploadVideoCompleteData;
import com.cinema.upload_service.dto.response.VideoChunkUploadData;
import com.cinema.upload_service.dto.response.VideoUploadSessionData;
import com.cinema.upload_service.dto.response.VideoUploadSessionStatusData;
import com.cinema.upload_service.service.UploadService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import com.cinema.Enum.SuccessMessage;
import java.util.UUID;

@RestController
@RequestMapping("/api/uploads")
@RequiredArgsConstructor
public class UploadController extends BaseController {

    private final UploadService uploadService;
    private final VideoUploadAdmission videoUploadAdmission;

    @PostMapping(value = "/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<APIResponse<UploadFilesData>> uploadImages(
            @RequestParam("files") MultipartFile[] files,
            HttpServletRequest request) {
        UploadFilesData data = uploadService.uploadImages(files, request);
        return ok(SuccessMessage.UPLOAD_IMAGES_COMPLETED, data);
    }

    @PostMapping("/videos/sessions")
    public ResponseEntity<APIResponse<VideoUploadSessionData>> createVideoSession(
            @Valid @RequestBody CreateVideoUploadSessionRequest requestBody,
            HttpServletRequest request) {
        requireVideoUploader(request);
        try {
            VideoUploadSessionData data = uploadService.createVideoSession(requestBody, request);
            return ok(SuccessMessage.VIDEO_UPLOAD_SESSION_CREATED, data);
        } catch (BusinessException ex) {
            if (ex.getErrorCode() != ErrorCode.VIDEO_UPLOAD_CAPACITY) throw ex;
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, "5")
                    .build();
        }
    }

    @PostMapping("/videos/sessions/{sessionId}/slot")
    public ResponseEntity<Void> reserveVideoUploadSlot(@PathVariable UUID sessionId, HttpServletRequest request) {
        requireVideoUploader(request);
        uploadService.validateVideoUploadAccess(sessionId, request);
        return videoUploadAdmission.reserve(sessionId) ? ResponseEntity.noContent().build() : retryLater();
    }

    @PutMapping(value = "/videos/sessions/{sessionId}/chunks/{index}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<APIResponse<VideoChunkUploadData>> uploadVideoChunk(
            @PathVariable UUID sessionId,
            @PathVariable int index,
            HttpServletRequest request) {
        requireVideoUploader(request);
        uploadService.validateVideoUploadAccess(sessionId, request);
        if (!videoUploadAdmission.tryStart(sessionId)) {
            return retryLater();
        }
        try {
            VideoChunkUploadData data = uploadService.uploadVideoChunk(sessionId, index, request);
            return ok(SuccessMessage.VIDEO_CHUNK_UPLOADED, data);
        } finally {
            videoUploadAdmission.finish(sessionId);
        }
    }

    @GetMapping("/videos/sessions/{sessionId}")
    public ResponseEntity<APIResponse<VideoUploadSessionStatusData>> getVideoSessionStatus(
            @PathVariable UUID sessionId,
            HttpServletRequest request) {
        requireVideoUploader(request);
        VideoUploadSessionStatusData data = uploadService.getVideoSessionStatus(sessionId, request);
        return ok(SuccessMessage.VIDEO_UPLOAD_STATUS_FETCHED, data);
    }

    @PostMapping("/videos/sessions/{sessionId}/complete")
    public ResponseEntity<APIResponse<UploadVideoCompleteData>> completeVideoUpload(
            @PathVariable UUID sessionId,
            HttpServletRequest request) {
        requireVideoUploader(request);
        if (!videoUploadAdmission.tryStart(sessionId)) return retryLater();
        try {
            UploadVideoCompleteData data = uploadService.completeVideoUpload(sessionId, request);
            return ok(SuccessMessage.VIDEO_UPLOAD_COMPLETED, data);
        } finally {
            videoUploadAdmission.finish(sessionId);
        }
    }

    @DeleteMapping("/videos/sessions/{sessionId}")
    public ResponseEntity<Void> cancelVideoSession(@PathVariable UUID sessionId, HttpServletRequest request) {
        requireVideoUploader(request);
        if (!videoUploadAdmission.tryStart(sessionId)) return retryLater();
        try {
            uploadService.cancelVideoSession(sessionId, request);
            return ResponseEntity.noContent().build();
        } finally {
            videoUploadAdmission.finish(sessionId);
        }
    }

    private <T> ResponseEntity<T> retryLater() {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, "2")
                .build();
    }

    private void requireVideoUploader(HttpServletRequest request) {
        RequestAuthUtils.requireUserId(request);
        RequestAuthUtils.requireAnyRole(request, "ADMIN", "MANAGER");
    }
}
