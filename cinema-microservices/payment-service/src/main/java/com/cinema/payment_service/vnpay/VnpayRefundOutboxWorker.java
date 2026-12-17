package com.cinema.payment_service.vnpay;

import com.cinema.payment_service.dto.response.RefundResponse;
import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.enums.PaymentTransactionStatus;
import com.cinema.payment_service.repository.PaymentTransactionRepository;
import com.cinema.payment_service.support.VnpayPaymentGateway;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class VnpayRefundOutboxWorker {
    private static final int MAX_CONSECUTIVE_ERRORS = 6;
    private static final long MAX_REFUND_WAIT_SECONDS = 24 * 60 * 60;

    private final VnpayRefundOutboxRepository refunds;
    private final PaymentTransactionRepository payments;
    private final VnpayPaymentGateway vnpayPaymentGateway;
    private final TransactionTemplate transactions;

    @Scheduled(fixedDelayString = "${cinema.vnpay-refund.poll-ms:1000}", scheduler = "vnpayRefundScheduler")
    public void processDueRefunds() {
        for (int i = 0; i < 10 && !Thread.currentThread().isInterrupted(); i++) {
            RefundClaim claim = transactions.execute(status -> claimNext());
            if (claim == null) {
                return;
            }
            process(claim);
        }
    }

    private RefundClaim claimNext() {
        return refunds.lockNextDue(Instant.now()).map(entry -> {
            String action = entry.claim(Instant.now());
            return new RefundClaim(entry.getId(), entry.getPaymentTransactionId(),
                    entry.getRefundProviderReference(), entry.getReason(), action, entry.getAttempts(),
                    entry.getConsecutiveErrors(), entry.getCreatedAt());
        }).orElse(null);
    }

    private void process(RefundClaim claim) {
        PaymentTransaction payment = payments.findById(claim.paymentTransactionId()).orElse(null);
        if (payment == null) {
            finishFailure(claim, null, "PAYMENT_TRANSACTION_NOT_FOUND");
            return;
        }

        if ("QUERY".equals(claim.action())
                && claim.createdAt().plusSeconds(MAX_REFUND_WAIT_SECONDS).isBefore(Instant.now())) {
            finishFailure(claim, null, "VNPAY_REFUND_STATUS_NOT_CONFIRMED_WITHIN_24_HOURS");
            return;
        }

        try {
            RefundResponse response = "QUERY".equals(claim.action())
                    ? vnpayPaymentGateway.queryRefundStatus(payment, claim.refundProviderReference())
                    : vnpayPaymentGateway.refund(payment, payment.getRefundAmount(), claim.reason(), "127.0.0.1");
            finishResponse(claim, response);
        } catch (RuntimeException exception) {
            long delaySeconds = Math.min(300, 5L << Math.min(claim.attempts(), 6));
            transactions.executeWithoutResult(status -> refunds.findLockedById(claim.id()).ifPresent(entry -> {
                entry.retry(Instant.now().plusSeconds(delaySeconds), exception.getClass().getSimpleName());
                if (entry.hasTooManyConsecutiveErrors(MAX_CONSECUTIVE_ERRORS)) {
                    entry.review(entry.getLastResponseCode(), entry.getLastTransactionStatus(),
                            "VNPAY_REFUND_MAX_RETRIES_EXCEEDED");
                    payments.findById(entry.getPaymentTransactionId()).ifPresent(retryPayment -> {
                        retryPayment.setFailureReason("VNPAY_REFUND_REQUIRES_MANUAL_REVIEW");
                        payments.save(retryPayment);
                    });
                }
            }));
            log.warn("VNPAY refund operation deferred transactionId={} action={} errorType={}",
                    claim.paymentTransactionId(), claim.action(), exception.getClass().getSimpleName());
        }
    }

    private void finishResponse(RefundClaim claim, RefundResponse response) {
        transactions.executeWithoutResult(status -> refunds.findLockedById(claim.id()).ifPresent(entry -> {
            PaymentTransaction payment = payments.findById(entry.getPaymentTransactionId()).orElse(null);
            if (payment == null) {
                entry.review(response.getResponseCode(), response.getTransactionStatus(),
                        "PAYMENT_TRANSACTION_NOT_FOUND");
                return;
            }
            Instant now = Instant.now();
            if (response.completed()) {
                entry.complete(response.getProviderTransactionNumber(), response.getResponseCode(),
                        response.getTransactionStatus(), now);
                payment.setStatus(PaymentTransactionStatus.REFUNDED);
                payment.setRefundedAt(response.getRefundedAt() == null
                        ? LocalDateTime.now() : response.getRefundedAt());
                payment.setFailureReason(null);
            } else if (response.processing() || response.accepted()) {
                entry.waitForStatus(response.getProviderTransactionNumber(), response.getResponseCode(),
                        response.getTransactionStatus(), now.plusSeconds(30));
                payment.setFailureReason("VNPAY_REFUND_PROCESSING");
            } else {
                String reason = "VNPAY_REFUND_REJECTED_" + response.getResponseCode()
                        + "_" + response.getTransactionStatus();
                entry.review(response.getResponseCode(), response.getTransactionStatus(), reason);
                payment.setFailureReason("VNPAY_REFUND_REQUIRES_MANUAL_REVIEW");
            }
            payments.save(payment);
        }));
    }

    private void finishFailure(RefundClaim claim, RefundResponse response, String reason) {
        transactions.executeWithoutResult(status -> refunds.findLockedById(claim.id()).ifPresent(entry -> {
            entry.review(response == null ? null : response.getResponseCode(),
                    response == null ? null : response.getTransactionStatus(), reason);
            payments.findById(entry.getPaymentTransactionId()).ifPresent(payment -> {
                payment.setFailureReason("VNPAY_REFUND_REQUIRES_MANUAL_REVIEW");
                payments.save(payment);
            });
        }));
    }

    private record RefundClaim(
            UUID id,
            UUID paymentTransactionId,
            String refundProviderReference,
            String reason,
            String action,
            int attempts,
            int consecutiveErrors,
            Instant createdAt) {
    }
}
