package com.cinema.messaging;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

public record BookingConfirmedEvent(
        UUID eventId, UUID bookingId, UUID paymentTransactionId, UUID userId,
        UUID cinemaId, UUID showtimeId, BigDecimal paidAmount,
        long loyaltyPointsUsed, long loyaltyPointsEarned, String email, LocalDateTime occurredAt) {
    public static final String TOPIC = "booking.events.v1";
    public static final String EMAIL_GROUP = "ticket-email";
    public static final String LOYALTY_GROUP = "loyalty";
    public static final String ANALYTICS_GROUP = "booking-analytics";
}
