package com.cinema.booking_service.services;

import com.cinema.booking_service.entity.Booking;
import com.cinema.booking_service.entity.BookingSeatItem;
import com.cinema.booking_service.enums.BookingStatus;
import com.cinema.booking_service.enums.PaymentStatus;
import com.cinema.booking_service.grpc.CinemaGrpcClient;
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
            bookings, seats, cinemas, Base64.getEncoder().encodeToString(new byte[32]), 30, 30);
    private final UUID staffId = UUID.randomUUID();
    private final Booking booking = new Booking();
    private final BookingSeatItem firstSeat = new BookingSeatItem();
    private final BookingSeatItem secondSeat = new BookingSeatItem();
    private String token;

    @BeforeEach
    void setUp() {
        booking.setId(UUID.randomUUID());
        booking.setCinemaId(UUID.randomUUID());
        booking.setUserId(UUID.randomUUID());
        booking.setBookingStatus(BookingStatus.CONFIRMED);
        booking.setPaymentStatus(PaymentStatus.PAID);
        booking.setShowtimeStartDateTime(LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh")));
        firstSeat.setSeatCode("A3");
        secondSeat.setSeatCode("A4");
        booking.setSeatItems(List.of(firstSeat, secondSeat));
        token = service.issueForBooking(booking).tickets().get(0).token();

        when(bookings.findLockedByIdAndIsDeletedFalse(booking.getId())).thenReturn(Optional.of(booking));
        when(seats.findBookingIdByQrHash(firstSeat.getQrTokenHash())).thenReturn(Optional.of(booking.getId()));
        when(seats.findByBookingIdAndQrTokenHash(booking.getId(), firstSeat.getQrTokenHash()))
                .thenReturn(Optional.of(firstSeat));
        when(cinemas.getCinemaIdsByUserId(staffId, "STAFF")).thenReturn(List.of(booking.getCinemaId()));
    }

    @Test
    void publishesSameCodeOnRetryAndKeepsCodesSeparateBySeat() {
        var tickets = service.issueForBooking(booking).tickets();
        assertEquals(token, tickets.get(0).token());
        assertNotEquals(token, tickets.get(1).token());
        assertNotEquals(token, firstSeat.getQrTokenEncrypted());
        assertEquals(token, service.getMyTickets(booking.getId(), booking.getUserId()).get(0).qrCode());
        assertThrows(BusinessException.class, () -> service.getMyTickets(booking.getId(), UUID.randomUUID()));
    }

    @Test
    void consumesOnlyOneSeatAndReturnsSameResultForTheSameScan() {
        var scan = new TicketCheckInService.ScanRequest(token, UUID.randomUUID());
        var first = service.checkIn(scan, staffId, "STAFF");
        assertEquals("ACCEPTED", first.status());
        assertEquals(first, service.checkIn(scan, staffId, "STAFF"));
        assertEquals("ALREADY_USED", service.checkIn(
                new TicketCheckInService.ScanRequest(token, UUID.randomUUID()), staffId, "STAFF").status());
        assertNull(secondSeat.getCheckedInAt());
        var tickets = service.getMyTickets(booking.getId(), booking.getUserId());
        assertEquals("CHECKED_IN", tickets.get(0).status());
        assertEquals("NOT_CHECKED_IN", tickets.get(1).status());
    }

    @Test
    void rejectsWrongCinemaAndExpiredOrCancelledTickets() {
        var scan = new TicketCheckInService.ScanRequest(token, UUID.randomUUID());
        assertEquals("WRONG_CINEMA", service.checkIn(scan, UUID.randomUUID(), "STAFF").status());

        booking.setShowtimeStartDateTime(booking.getShowtimeStartDateTime().minusHours(1));
        assertEquals("TOO_LATE", service.checkIn(scan, staffId, "STAFF").status());
        assertEquals("NO_SHOW", service.getMyTickets(booking.getId(), booking.getUserId()).get(0).status());

        booking.setBookingStatus(BookingStatus.CANCELLED);
        assertEquals("INVALID_TICKET", service.checkIn(scan, staffId, "STAFF").status());
        assertTrue(service.getMyTickets(booking.getId(), booking.getUserId()).isEmpty());
        assertNull(firstSeat.getCheckedInAt());
    }
}
