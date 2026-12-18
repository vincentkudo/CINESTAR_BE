package com.cinema.payment_service.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payment_refund_outbox", indexes =
        @Index(name = "idx_payment_refund_due", columnList = "payment_method,status,next_attempt_at"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentRefundOutboxEntry {
    @Id
    private UUID id;

    @Column(name = "payment_transaction_id", nullable = false, unique = true)
    private UUID paymentTransactionId;

    @Column(name = "payment_method", length = 40, updatable = false)
    private String paymentMethod;

    @Column(name = "booking_id", nullable = false)
    private UUID bookingId;

    @Column(name = "reason", nullable = false, length = 80)
    private String reason;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "consecutive_errors", nullable = false)
    private int consecutiveErrors;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "refund_provider_reference", length = 120)
    private String refundProviderReference;

    @Column(name = "last_response_code", length = 8)
    private String lastResponseCode;

    @Column(name = "last_transaction_status", length = 20)
    private String lastTransactionStatus;

    @Column(name = "last_error", columnDefinition = "text")
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    private Instant completedAt;

    public PaymentRefundOutboxEntry(PaymentTransaction transaction, String reason, Instant now) {
        id = transaction.getId();
        paymentTransactionId = transaction.getId();
        paymentMethod = transaction.getPaymentMethod();
        bookingId = transaction.getBookingId();
        this.reason = reason;
        status = "PENDING";
        nextAttemptAt = now;
        createdAt = now;
    }

    public boolean isAwaitingRefundStatus() {
        return "WAITING".equals(status) || ("PROCESSING".equals(status) && "QUERY".equals(claimedAction));
    }

    @Column(name = "claimed_action", length = 12)
    private String claimedAction;

    public String claim(Instant now) {
        claimedAction = isAwaitingRefundStatus() ? "QUERY" : "REFUND";
        attempts++;
        status = "PROCESSING";
        nextAttemptAt = now.plusSeconds(120);
        lastError = null;
        return claimedAction;
    }

    public void waitForStatus(String providerReference, String responseCode, String transactionStatus, Instant nextCheck) {
        status = "WAITING";
        refundProviderReference = providerReference;
        lastResponseCode = responseCode;
        lastTransactionStatus = transactionStatus;
        nextAttemptAt = nextCheck;
        lastError = null;
        claimedAction = null;
        consecutiveErrors = 0;
    }

    public void retry(Instant nextAttempt, String error) {
        status = isAwaitingRefundStatus() ? "WAITING" : "PENDING";
        nextAttemptAt = nextAttempt;
        lastError = error;
        claimedAction = null;
        consecutiveErrors++;
    }

    public void complete(String providerReference, String responseCode, String transactionStatus, Instant now) {
        status = "COMPLETED";
        refundProviderReference = providerReference;
        lastResponseCode = responseCode;
        lastTransactionStatus = transactionStatus;
        nextAttemptAt = null;
        completedAt = now;
        lastError = null;
        claimedAction = null;
        consecutiveErrors = 0;
    }

    public void review(String responseCode, String transactionStatus, String error) {
        status = "REVIEW";
        lastResponseCode = responseCode;
        lastTransactionStatus = transactionStatus;
        nextAttemptAt = null;
        lastError = error;
        claimedAction = null;
    }

    public boolean hasTooManyConsecutiveErrors(int maximum) {
        return consecutiveErrors >= maximum;
    }

}
