package com.cinema.payment_service.support;

import com.cinema.payment_service.dto.response.RefundResponse;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RefundResponseTest {
    @Test
    void acceptedRefundStillProcessingIsNotMarkedCompleted() {
        RefundResponse response = RefundResponse.builder()
                .responseCode("00")
                .transactionType("02")
                .transactionStatus("05")
                .build();

        assertTrue(response.accepted());
        assertTrue(response.processing());
        assertFalse(response.completed());
    }

    @Test
    void onlySuccessfulRefundTransactionStatusIsCompleted() {
        RefundResponse response = RefundResponse.builder()
                .responseCode("00")
                .transactionType("02")
                .transactionStatus("00")
                .build();

        assertTrue(response.completed());
    }

    @Test
    void rejectedRefundIsNotAcceptedOrCompleted() {
        RefundResponse response = RefundResponse.builder()
                .responseCode("95")
                .transactionType("02")
                .transactionStatus("09")
                .build();

        assertFalse(response.accepted());
        assertFalse(response.completed());
    }
}
