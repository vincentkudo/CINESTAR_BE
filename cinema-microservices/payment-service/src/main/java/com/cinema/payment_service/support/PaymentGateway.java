package com.cinema.payment_service.support;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.dto.response.CheckoutResponse;
import com.cinema.payment_service.grpc.BookingGrpcClient.BookingPaymentContext;

import java.time.LocalDateTime;

public interface PaymentGateway {
    String paymentMethod();

    default void validateConfiguration() {}

    default boolean isPaymentAfterReservationExpiry(LocalDateTime paidAt, LocalDateTime reservedUntil) {
        return paidAt != null && reservedUntil != null && paidAt.isAfter(reservedUntil);
    }

    CheckoutResponse openCheckout(PaymentTransaction transaction, BookingPaymentContext booking, String clientIp);
}
