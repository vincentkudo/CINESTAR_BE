package com.cinema.payment_service.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;

@JsonIgnoreProperties(ignoreUnknown = true)
public record SepayIncomingTransferRequest(Long id, String transferType, String accountNumber, String subAccount,
        String code, String content, BigDecimal transferAmount, String transactionDate, String referenceCode) {}
