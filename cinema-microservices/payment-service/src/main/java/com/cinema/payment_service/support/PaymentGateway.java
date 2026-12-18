package com.cinema.payment_service.support;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.dto.response.CheckoutResponse;
import com.cinema.payment_service.grpc.BookingGrpcClient.BookingPaymentContext;

import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.UUID;

public interface PaymentGateway {
    String paymentMethod();

    default void validateConfiguration() {}

    String createOrderReference(UUID bookingId, UUID idempotencyKey);

    default void validateCheckoutAmount(BigDecimal amount) {}

    default void onCheckoutSaved(PaymentTransaction transaction) {}

    default boolean isPaymentAfterReservationExpiry(LocalDateTime paidAt, LocalDateTime reservedUntil) {
        return paidAt != null && reservedUntil != null && paidAt.isAfter(reservedUntil);
    }

    CheckoutResponse openCheckout(PaymentTransaction transaction, BookingPaymentContext booking, String clientIp);
}
