package com.cinema.payment_service.support;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record GatewayPaymentNotification(
        String paymentMethod, String orderReference, String providerReference, String eventKey,
        BigDecimal amount, LocalDateTime paidAt, boolean paid, String failureReason, String bankReference) {

    public GatewayPaymentNotification(String paymentMethod, String orderReference, String providerReference,
            String eventKey, BigDecimal amount, LocalDateTime paidAt, boolean paid, String failureReason) {
        this(paymentMethod, orderReference, providerReference, eventKey, amount, paidAt, paid, failureReason, null);
    }

    public enum Outcome {
        RECORDED, ALREADY_PROCESSED, ORDER_NOT_FOUND, AMOUNT_MISMATCH
    }
}
