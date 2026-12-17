package com.cinema.messaging;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.util.List;
import java.time.LocalDateTime;
import java.util.UUID;

@JsonIgnoreProperties(ignoreUnknown = true)
public record BookingConfirmedEvent(
        UUID eventId, UUID bookingId, UUID paymentTransactionId, UUID userId,
        UUID cinemaId, UUID showtimeId, BigDecimal paidAmount,
        long loyaltyPointsUsed, long loyaltyPointsEarned, String email, LocalDateTime occurredAt,
        TicketDetails ticketDetails) {

    public BookingConfirmedEvent(UUID eventId, UUID bookingId, UUID paymentTransactionId, UUID userId,
            UUID cinemaId, UUID showtimeId, BigDecimal paidAmount, long loyaltyPointsUsed,
            long loyaltyPointsEarned, String email, LocalDateTime occurredAt) {
        this(eventId, bookingId, paymentTransactionId, userId, cinemaId, showtimeId, paidAmount,
                loyaltyPointsUsed, loyaltyPointsEarned, email, occurredAt, null);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TicketDetails(String filmTitle, String cinemaName, String hallName,
                                LocalDateTime startsAt, LocalDateTime endsAt, List<TicketQr> tickets) {}

    public record TicketQr(String seatCode, String token) {}
    public static final String TOPIC = "booking.events.v1";
    public static final String EMAIL_GROUP = "ticket-email";
    public static final String LOYALTY_GROUP = "loyalty";
    public static final String ANALYTICS_GROUP = "booking-analytics";
}
