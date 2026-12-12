package com.cinema.booking_service.services;

import com.cinema.booking_service.entity.Booking;
import com.cinema.booking_service.entity.BookingSeatItem;
import com.cinema.booking_service.enums.BookingStatus;
import com.cinema.booking_service.enums.PaymentStatus;
import com.cinema.booking_service.grpc.CinemaGrpcClient;
import com.cinema.booking_service.repository.BookingRepository;
import com.cinema.booking_service.repository.BookingSeatItemRepository;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import com.cinema.messaging.BookingConfirmedEvent.TicketDetails;
import com.cinema.messaging.BookingConfirmedEvent.TicketQr;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class TicketCheckInService {
    private static final ZoneId CINEMA_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final int IV_BYTES = 12;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder TOKEN_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final BookingRepository bookings;
    private final BookingSeatItemRepository seats;
    private final CinemaGrpcClient cinemas;
    private final SecretKeySpec encryptionKey;
    private final long opensBeforeMinutes;
    private final long closesAfterMinutes;

    public TicketCheckInService(BookingRepository bookings, BookingSeatItemRepository seats,
            CinemaGrpcClient cinemas,
            @Value("${cinema.tickets.encryption-key:}") String key,
            @Value("${cinema.tickets.opens-before-minutes:30}") long opensBeforeMinutes,
            @Value("${cinema.tickets.closes-after-minutes:30}") long closesAfterMinutes) {
        this.bookings = bookings;
        this.seats = seats;
        this.cinemas = cinemas;
        this.opensBeforeMinutes = opensBeforeMinutes;
        this.closesAfterMinutes = closesAfterMinutes;
        byte[] decoded = key.isBlank() ? null : Base64.getDecoder().decode(key);
        if (decoded != null && decoded.length != 32) {
            throw new IllegalArgumentException("Ticket encryption key must contain 32 bytes");
        }
        if (opensBeforeMinutes < 0 || closesAfterMinutes < 0) {
            throw new IllegalArgumentException("Ticket check-in windows cannot be negative");
        }
        this.encryptionKey = decoded == null ? null : new SecretKeySpec(decoded, "AES");
    }

    public boolean isEnabled() {
        return encryptionKey != null;
    }

    /** Caller holds the booking lock. Seat changes are committed with the outbox event. */
    public TicketDetails issueForBooking(Booking booking) {
        if (!isEnabled()) return null;
        List<TicketQr> tickets = booking.getSeatItems().stream()
                .map(seat -> new TicketQr(seat.getSeatCode(), issueOrRead(seat)))
                .toList();
        return new TicketDetails(booking.getFilmTitle(), booking.getTicketCinemaName(),
                booking.getTicketHallName(), booking.getShowtimeStartDateTime(), tickets);
    }

    @Transactional
    public List<CustomerTicket> getMyTickets(UUID bookingId, UUID userId) {
        Booking booking = requireLockedBooking(bookingId);
        if (!userId.equals(booking.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (!isEnabled() || !canUseTicket(booking)) return List.of();

        Instant now = Instant.now();
        LocalDateTime localNow = LocalDateTime.ofInstant(now, CINEMA_ZONE);
        boolean closed = booking.getShowtimeStartDateTime() != null
                && localNow.isAfter(booking.getShowtimeStartDateTime().plusMinutes(closesAfterMinutes));
        return booking.getSeatItems().stream().map(seat -> {
            if (seat.getCheckedInAt() != null) {
                return new CustomerTicket(seat.getSeatCode(), null, "CHECKED_IN", seat.getCheckedInAt());
            }
            if (closed) return new CustomerTicket(seat.getSeatCode(), null, "NO_SHOW", null);
            return new CustomerTicket(seat.getSeatCode(), issueOrRead(seat), "NOT_CHECKED_IN", null);
        }).toList();
    }

    @Transactional
    public ScanResult checkIn(ScanRequest request, UUID userId, String role) {
        String hash = hash(request.qrCode());
        UUID bookingId = seats.findBookingIdByQrHash(hash).orElse(null);
        if (bookingId == null) return ScanResult.failure("INVALID_TICKET");

        Booking booking = requireLockedBooking(bookingId);
        if (!"ADMIN".equals(role) && !cinemas.getCinemaIdsByUserId(userId, role).contains(booking.getCinemaId())) {
            return ScanResult.failure("WRONG_CINEMA");
        }
        BookingSeatItem seat = seats.findByBookingIdAndQrTokenHash(bookingId, hash)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (seat.getCheckedInAt() != null) {
            boolean sameScan = request.requestId().equals(seat.getCheckInRequestId())
                    && userId.equals(seat.getCheckedInBy());
            return result(sameScan ? "ACCEPTED" : "ALREADY_USED", booking, seat);
        }
        if (!canUseTicket(booking) || booking.getShowtimeStartDateTime() == null) {
            return ScanResult.failure("INVALID_TICKET");
        }

        Instant now = Instant.now();
        LocalDateTime localNow = LocalDateTime.ofInstant(now, CINEMA_ZONE);
        LocalDateTime start = booking.getShowtimeStartDateTime();
        if (localNow.isBefore(start.minusMinutes(opensBeforeMinutes))) return ScanResult.failure("TOO_EARLY");
        if (localNow.isAfter(start.plusMinutes(closesAfterMinutes))) return ScanResult.failure("TOO_LATE");

        seat.setCheckedInAt(now);
        seat.setCheckedInBy(userId);
        seat.setCheckInRequestId(request.requestId());
        return result("ACCEPTED", booking, seat);
    }

    private Booking requireLockedBooking(UUID bookingId) {
        return bookings.findLockedByIdAndIsDeletedFalse(bookingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private boolean canUseTicket(Booking booking) {
        return booking.getBookingStatus() == BookingStatus.CONFIRMED
                && booking.getPaymentStatus() == PaymentStatus.PAID;
    }

    private ScanResult result(String status, Booking booking, BookingSeatItem seat) {
        return new ScanResult(status, booking.getFilmTitle(), booking.getTicketHallName(),
                seat.getSeatCode(), seat.getCheckedInAt());
    }

    private String issueOrRead(BookingSeatItem seat) {
        if (seat.getQrTokenEncrypted() != null) return decrypt(seat.getQrTokenEncrypted());
        byte[] random = new byte[24];
        RANDOM.nextBytes(random);
        String token = TOKEN_ENCODER.encodeToString(random);
        seat.setQrTokenHash(hash(token));
        seat.setQrTokenEncrypted(encrypt(token));
        return token;
    }

    private String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot hash ticket token", ex);
        }
    }

    private String encrypt(String token) {
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, iv, token.getBytes(StandardCharsets.US_ASCII));
        return TOKEN_ENCODER.encodeToString(ByteBuffer.allocate(iv.length + encrypted.length)
                .put(iv).put(encrypted).array());
    }

    private String decrypt(String value) {
        ByteBuffer bytes = ByteBuffer.wrap(Base64.getUrlDecoder().decode(value));
        byte[] iv = new byte[IV_BYTES];
        bytes.get(iv);
        byte[] encrypted = new byte[bytes.remaining()];
        bytes.get(encrypted);
        return new String(crypt(Cipher.DECRYPT_MODE, iv, encrypted), StandardCharsets.US_ASCII);
    }

    private byte[] crypt(int mode, byte[] iv, byte[] input) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, encryptionKey, new GCMParameterSpec(128, iv));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot process ticket token", ex);
        }
    }

    public record ScanRequest(@Pattern(regexp = "[A-Za-z0-9_-]{32}") @NotNull String qrCode,
                              @NotNull UUID requestId) {}
    public record CustomerTicket(String seatCode, String qrCode, String status, Instant checkedInAt) {}
    public record ScanResult(String status, String filmTitle, String hallName, String seatCode, Instant checkedInAt) {
        static ScanResult failure(String status) {
            return new ScanResult(status, null, null, null, null);
        }
    }
}
