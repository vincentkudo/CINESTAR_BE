package com.cinema.payment_service.support;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.dto.response.RefundResponse;

import java.math.BigDecimal;

public interface RefundablePaymentGateway extends PaymentGateway {
    RefundResponse refund(PaymentTransaction transaction, BigDecimal amount, String reason, String clientIp);
}
