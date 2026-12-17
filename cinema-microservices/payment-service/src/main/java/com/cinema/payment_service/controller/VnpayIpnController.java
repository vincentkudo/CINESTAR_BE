package com.cinema.payment_service.controller;

import com.cinema.payment_service.services.PaymentSessionService;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class VnpayIpnController {
    private final PaymentSessionService paymentSessionService;

    @GetMapping("/api/payments/webhooks/vnpay")
    public Map<String, String> notifyPayment(@RequestParam MultiValueMap<String, String> parameters) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (var parameter : parameters.entrySet()) {
            if (!parameter.getKey().startsWith("vnp_")) continue;
            if (parameter.getValue().size() != 1) {
                return Map.of("RspCode", "97", "Message", "Invalid parameters");
            }
            fields.put(parameter.getKey(), parameter.getValue().get(0));
        }
        return paymentSessionService.handleVnpayIpn(fields);
    }
}
