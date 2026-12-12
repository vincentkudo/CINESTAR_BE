package com.cinema.booking_service.services;

import com.cinema.booking_service.entity.Booking;
import com.cinema.booking_service.entity.BookingSeatItem;
import com.cinema.booking_service.enums.BookingStatus;
import com.cinema.booking_service.enums.PaymentStatus;
import com.cinema.booking_service.grpc.CinemaGrpcClient;
import com.cinema.booking_service.grpc.HallGrpcClient;
import com.cinema.booking_service.grpc.ShowtimeGrpcClient;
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
import java.util.Base64;
import java.util.Comparator;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class TicketCheckInService {
    private static final int IV_BYTES = 12;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder TOKEN_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final BookingRepository bookings;
    private final BookingSeatItemRepository seats;
    private final CinemaGrpcClient cinemas;
    private final ShowtimeGrpcClient showtimes;
    private final HallGrpcClient halls;
    private final SecretKeySpec encryptionKey;

    public TicketCheckInService(BookingRepository bookings, BookingSeatItemRepository seats,
            CinemaGrpcClient cinemas, ShowtimeGrpcClient showtimes, HallGrpcClient halls,
            @Value("${cinema.tickets.encryption-key:}") String key) {
        this.bookings = bookings;
        this.seats = seats;
        this.cinemas = cinemas;
        this.showtimes = showtimes;
        this.halls = halls;
        byte[] decoded = key.isBlank() ? null : Base64.getDecoder().decode(key);
        if (decoded != null && decoded.length != 32) {
            throw new IllegalArgumentException("Ticket encryption key must contain 32 bytes");
        }

        this.encryptionKey = decoded == null ? null : new SecretKeySpec(decoded, "AES");
    }

    public boolean isEnabled() {
        return encryptionKey != null;
    }

    /** Caller holds the booking lock. The booking QR is committed with the outbox event. */
    public TicketDetails issueForBooking(Booking booking) {
        if (!isEnabled() || booking.getSeatItems().isEmpty()) return null;
        var ticket = new TicketQr(seatCodes(booking.getSeatItems()), issueOrRead(booking));
        return new TicketDetails(booking.getFilmTitle(), booking.getTicketCinemaName(),
                booking.getTicketHallName(), booking.getShowtimeStartDateTime(), List.of(ticket));
    }

    @Transactional
    public List<CustomerTicket> getMyTickets(UUID bookingId, UUID userId) {
        Booking booking = requireLockedBooking(bookingId);
        if (!userId.equals(booking.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        List<BookingSeatItem> bookingSeats = booking.getSeatItems();
        if (!isEnabled() || !canUseTicket(booking) || bookingSeats.isEmpty()) return List.of();

        String seatsLabel = seatCodes(bookingSeats);
        Instant lastCheckIn = lastCheckIn(bookingSeats);
        List<BookingSeatItem> remaining = bookingSeats.stream()
                .filter(seat -> seat.getCheckedInAt() == null)
                .toList();
        if (remaining.isEmpty()) {
            return List.of(new CustomerTicket(seatsLabel, null, "CHECKED_IN", lastCheckIn));
        }

        String status = lastCheckIn != null ? "PARTIALLY_CHECKED_IN" : "NOT_CHECKED_IN";
        return List.of(new CustomerTicket(seatsLabel, issueOrRead(booking), status, lastCheckIn));
    }

    @Transactional
    public ScanResult checkIn(ScanRequest request, UUID userId, String role) {
        String hash = hash(request.qrCode());
        UUID bookingId = bookings.findIdByQrTokenHash(hash)
                .or(() -> seats.findBookingIdByQrHash(hash))
                .orElse(null);
        if (bookingId == null) return ScanResult.failure("INVALID_TICKET");

        Booking booking = requireLockedBooking(bookingId);
        if (!"ADMIN".equals(role) && !cinemas.getCinemaIdsByUserId(userId, role).contains(booking.getCinemaId())) {
            return ScanResult.failure("WRONG_CINEMA");
        }
        // Booking codes admit the whole order. Keep already-issued seat codes usable for that seat.
        List<BookingSeatItem> matchingSeats = hash.equals(booking.getQrTokenHash())
                ? booking.getSeatItems()
                : booking.getSeatItems().stream().filter(seat -> hash.equals(seat.getQrTokenHash())).toList();
        if (matchingSeats.isEmpty()) return ScanResult.failure("INVALID_TICKET");

        List<BookingSeatItem> replay = matchingSeats.stream()
                .filter(seat -> request.requestId().equals(seat.getCheckInRequestId())
                        && userId.equals(seat.getCheckedInBy()))
                .toList();
        if (!replay.isEmpty()) return result("ACCEPTED", booking, replay);

        List<BookingSeatItem> remaining = matchingSeats.stream()
                .filter(seat -> seat.getCheckedInAt() == null)
                .toList();
        if (remaining.isEmpty()) return result("ALREADY_USED", booking, matchingSeats);
        if (!canUseTicket(booking)) {
            return ScanResult.failure("INVALID_TICKET");
        }

        Instant now = Instant.now();


        for (BookingSeatItem seat : remaining) {
            seat.setCheckedInAt(now);
            seat.setCheckedInBy(userId);
            seat.setCheckInRequestId(request.requestId());
        }
        return result("ACCEPTED", booking, remaining);
    }
    private Booking requireLockedBooking(UUID bookingId) {
        return bookings.findLockedByIdAndIsDeletedFalse(bookingId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private boolean canUseTicket(Booking booking) {
        return booking.getBookingStatus() == BookingStatus.CONFIRMED
                && booking.getPaymentStatus() == PaymentStatus.PAID;
    }

    private ScanResult result(String status, Booking booking, List<BookingSeatItem> bookingSeats) {
        String cinemaName = booking.getTicketCinemaName();
        String hallName = booking.getTicketHallName();
        LocalDateTime startsAt = booking.getShowtimeStartDateTime();
        LocalDateTime endsAt = booking.getShowtimeEndDateTime();

        // Older bookings may not have venue snapshots.
        try {
            if (cinemaName == null && booking.getCinemaId() != null) {
                cinemaName = cinemas.getCinemaById(booking.getCinemaId()).name();
            }
        } catch (BusinessException ignored) {
            // Check-in is recorded even when a display name is unavailable.
        }

        if (booking.getShowtimeId() != null && (hallName == null || startsAt == null || endsAt == null)) {
            try {
                var showtime = showtimes.getShowtimeById(booking.getShowtimeId());
                if (startsAt == null) startsAt = showtime.getStartDateTime();
                if (endsAt == null) endsAt = showtime.getEndDateTime();
                if (hallName == null && showtime.getHallId() != null) {
                    hallName = halls.getHallById(showtime.getHallId()).name();
                }
            } catch (BusinessException ignored) {
                // Existing booking snapshots still describe the scan.
            }
        }

        return new ScanResult(status, booking.getFilmTitle(), cinemaName, hallName, startsAt,
                endsAt, seatCodes(bookingSeats), lastCheckIn(bookingSeats));
    }

    private String seatCodes(List<BookingSeatItem> bookingSeats) {
        return bookingSeats.stream().map(BookingSeatItem::getSeatCode).sorted().collect(Collectors.joining(", "));
    }

    private Instant lastCheckIn(List<BookingSeatItem> bookingSeats) {
        return bookingSeats.stream().map(BookingSeatItem::getCheckedInAt).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);
    }

    private String issueOrRead(Booking booking) {
        if (booking.getQrTokenEncrypted() != null) return decrypt(booking.getQrTokenEncrypted());
        byte[] random = new byte[24];
        RANDOM.nextBytes(random);
        String token = TOKEN_ENCODER.encodeToString(random);
        booking.setQrTokenHash(hash(token));
        booking.setQrTokenEncrypted(encrypt(token));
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
    public record ScanResult(String status, String filmTitle, String cinemaName, String hallName,
                             LocalDateTime showtimeStartDateTime, LocalDateTime showtimeEndDateTime,
                             String seatCode, Instant checkedInAt) {
        static ScanResult failure(String status) {
            return new ScanResult(status, null, null, null, null, null, null, null);
        }
    }
}
