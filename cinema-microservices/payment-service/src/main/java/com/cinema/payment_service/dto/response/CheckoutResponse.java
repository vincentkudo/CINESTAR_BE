package com.cinema.payment_service.dto.response;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class CheckoutResponse {
    private String payUrl;
    private String requestPayloadJson;
    private String responsePayloadJson;
}
