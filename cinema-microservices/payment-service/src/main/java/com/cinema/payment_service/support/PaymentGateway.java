package com.cinema.payment_service.support;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.grpc.BookingGrpcClient.BookingPaymentContext;

public interface PaymentGateway {
    String paymentMethod();

    default void validateConfiguration() {}

    Checkout openCheckout(PaymentTransaction transaction, BookingPaymentContext booking, String clientIp);

    record Checkout(String payUrl, String requestPayloadJson, String responsePayloadJson) {}
}
