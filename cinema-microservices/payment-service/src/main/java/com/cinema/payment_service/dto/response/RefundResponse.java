package com.cinema.payment_service.dto.response;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@Builder
public class RefundResponse {
    private String responseId;
    private String responseCode;
    private String message;
    private String terminalCode;
    private String transactionReference;
    private BigDecimal amount;
    private String bankCode;
    private LocalDateTime refundedAt;
    private String providerTransactionNumber;
    private String transactionType;
    private String transactionStatus;
    private String orderInfo;

    public boolean accepted() {
        return "00".equals(responseCode);
    }

    public boolean completed() {
        return accepted() && "00".equals(transactionStatus)
                && ("02".equals(transactionType) || "03".equals(transactionType));
    }

    public boolean processing() {
        return "05".equals(transactionStatus) || "06".equals(transactionStatus)
                || "94".equals(responseCode);
    }
}
