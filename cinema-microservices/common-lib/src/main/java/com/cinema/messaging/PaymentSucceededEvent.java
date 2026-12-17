package com.cinema.messaging;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

public record PaymentSucceededEvent(
        UUID paymentTransactionId, UUID bookingId, UUID showtimeId, BigDecimal paidAmount,
        long loyaltyPointsUsed, long loyaltyPointsEarned, LocalDateTime paidAt, String confirmationError) {

    public static final String TOPIC = "payment.succeeded.v1";
    public static final String BOOKING_GROUP = "booking-payment-confirmation";

    public PaymentSucceededEvent {
        Objects.requireNonNull(paymentTransactionId, "paymentTransactionId");
        Objects.requireNonNull(bookingId, "bookingId");
        Objects.requireNonNull(showtimeId, "showtimeId");
        Objects.requireNonNull(paidAmount, "paidAmount");
        Objects.requireNonNull(paidAt, "paidAt");
    }
}
