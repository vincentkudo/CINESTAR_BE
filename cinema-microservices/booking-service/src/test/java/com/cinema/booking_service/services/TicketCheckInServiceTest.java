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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TicketCheckInServiceTest {
    private final BookingRepository bookings = mock(BookingRepository.class);
    private final BookingSeatItemRepository seats = mock(BookingSeatItemRepository.class);
    private final CinemaGrpcClient cinemas = mock(CinemaGrpcClient.class);
    private final TicketCheckInService service = new TicketCheckInService(
            bookings, seats, cinemas, mock(ShowtimeGrpcClient.class), mock(HallGrpcClient.class), Base64.getEncoder().encodeToString(new byte[32]));
    private final UUID staffId = UUID.randomUUID();
    private final Booking booking = new Booking();
    private final BookingSeatItem firstSeat = new BookingSeatItem();
    private final BookingSeatItem secondSeat = new BookingSeatItem();
    private String token;

    @BeforeEach
    void setUp() {
        booking.setId(UUID.randomUUID());
        booking.setCinemaId(UUID.randomUUID());
        booking.setTicketCinemaName("Rạp test");
        booking.setTicketHallName("Phòng 2");
        booking.setFilmTitle("Phim test");
        booking.setUserId(UUID.randomUUID());
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        booking.setPaymentStatus(PaymentStatus.PAID);
        booking.setShowtimeStartDateTime(LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh")));
        firstSeat.setSeatCode("A3");
        secondSeat.setSeatCode("A4");
        booking.setSeatItems(List.of(firstSeat, secondSeat));
        token = service.issueForBooking(booking).tickets().get(0).token();

        when(bookings.findLockedByIdAndIsDeletedFalse(booking.getId())).thenReturn(Optional.of(booking));
        when(bookings.findIdByQrTokenHash(booking.getQrTokenHash())).thenReturn(Optional.of(booking.getId()));
        when(cinemas.getCinemaIdsByUserId(staffId, "STAFF")).thenReturn(List.of(booking.getCinemaId()));
    }

    @Test
    void publishesOneCodeForBothSeatsAndReusesIt() {
        var tickets = service.issueForBooking(booking).tickets();
        assertEquals(1, tickets.size());
        assertEquals("A3, A4", tickets.get(0).seatCode());
        assertEquals(token, tickets.get(0).token());
        assertNotEquals(token, booking.getQrTokenEncrypted());
        assertNull(firstSeat.getQrTokenHash());
        assertEquals(token, service.getMyTickets(booking.getId(), booking.getUserId()).get(0).qrCode());
        assertThrows(BusinessException.class, () -> service.getMyTickets(booking.getId(), UUID.randomUUID()));
    }

    @Test
    void consumesBothSeatsAndReturnsSameResultForTheSameScan() {
        var scan = new TicketCheckInService.ScanRequest(token, UUID.randomUUID());
        var first = service.checkIn(scan, staffId, "STAFF");
        assertEquals("ACCEPTED", first.status());
        assertEquals("A3, A4", first.seatCode());
        assertEquals("Phim test", first.filmTitle());
        assertEquals("Rạp test", first.cinemaName());
        assertEquals("Phòng 2", first.hallName());
        assertEquals(booking.getShowtimeStartDateTime(), first.showtimeStartDateTime());
        assertEquals(first, service.checkIn(scan, staffId, "STAFF"));
        assertEquals("ALREADY_USED", service.checkIn(
                new TicketCheckInService.ScanRequest(token, UUID.randomUUID()), staffId, "STAFF").status());
        assertNotNull(secondSeat.getCheckedInAt());
        var tickets = service.getMyTickets(booking.getId(), booking.getUserId());
        assertEquals(1, tickets.size());
        assertEquals("CHECKED_IN", tickets.get(0).status());
        assertEquals(token, tickets.get(0).qrCode());
    }

    @Test
    void olderSeatCodeStillWorksAndBookingCodeAdmitsOnlyRemainingSeats() throws Exception {
        String legacyToken = "x".repeat(32);
        String legacyHash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(legacyToken.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        firstSeat.setQrTokenHash(legacyHash);
        when(seats.findBookingIdByQrHash(legacyHash)).thenReturn(Optional.of(booking.getId()));

        var legacy = service.checkIn(new TicketCheckInService.ScanRequest(legacyToken, UUID.randomUUID()), staffId, "STAFF");
        assertEquals("A3", legacy.seatCode());
        assertNull(secondSeat.getCheckedInAt());

        var remaining = service.checkIn(new TicketCheckInService.ScanRequest(token, UUID.randomUUID()), staffId, "STAFF");
        assertEquals("ACCEPTED", remaining.status());
        assertEquals("A4", remaining.seatCode());
        assertNotNull(secondSeat.getCheckedInAt());
    }

    @Test
    void acceptsPaidTicketsBeforeOrAfterTheShowtime() {
        var scan = new TicketCheckInService.ScanRequest(token, UUID.randomUUID());
        booking.setShowtimeStartDateTime(booking.getShowtimeStartDateTime().plusDays(1));
        assertEquals("ACCEPTED", service.checkIn(scan, staffId, "STAFF").status());

        booking.setShowtimeStartDateTime(booking.getShowtimeStartDateTime().minusDays(2));
        firstSeat.setCheckedInAt(null);
        firstSeat.setCheckInRequestId(null);
        secondSeat.setCheckedInAt(null);
        secondSeat.setCheckInRequestId(null);
        assertNotNull(service.getMyTickets(booking.getId(), booking.getUserId()).get(0).qrCode());
        assertEquals("ACCEPTED", service.checkIn(scan, staffId, "STAFF").status());
    }

    @Test
    void rejectsWrongCinemaAndCancelledTickets() {
        var scan = new TicketCheckInService.ScanRequest(token, UUID.randomUUID());
        assertEquals("WRONG_CINEMA", service.checkIn(scan, UUID.randomUUID(), "STAFF").status());


        booking.setBookingStatus(BookingStatus.CANCELLED);
        assertEquals("INVALID_TICKET", service.checkIn(scan, staffId, "STAFF").status());
        assertTrue(service.getMyTickets(booking.getId(), booking.getUserId()).isEmpty());
        assertNull(firstSeat.getCheckedInAt());
    }
}
