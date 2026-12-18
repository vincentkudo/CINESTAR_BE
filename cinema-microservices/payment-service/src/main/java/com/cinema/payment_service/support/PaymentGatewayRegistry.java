package com.cinema.payment_service.support;

import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class PaymentGatewayRegistry {
    private final String activeMethod;
    private final PaymentGateway activeGateway;

    public PaymentGatewayRegistry(List<PaymentGateway> gateways,
            @Value("${payment.active-method}") String activeMethod) {
        Map<String, PaymentGateway> gatewaysByMethod = gateways.stream().collect(Collectors.toUnmodifiableMap(
                gateway -> normalize(gateway.paymentMethod()), Function.identity()));
        this.activeMethod = normalize(activeMethod);
        this.activeGateway = gatewaysByMethod.get(this.activeMethod);
        if (this.activeGateway == null) {
            throw new IllegalArgumentException("Unknown active payment method: " + this.activeMethod);
        }
    }

    public PaymentGateway resolve(String paymentMethod) {
        if (paymentMethod != null && !activeMethod.equals(normalize(paymentMethod))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        return activeGateway;
    }

    private static String normalize(String method) {
        return method.strip().toUpperCase(Locale.ROOT);
    }
}
