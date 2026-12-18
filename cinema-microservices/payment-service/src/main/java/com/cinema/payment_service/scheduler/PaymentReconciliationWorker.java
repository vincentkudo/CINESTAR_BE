package com.cinema.payment_service.scheduler;

import com.cinema.payment_service.dto.response.RefundResponse;
import com.cinema.payment_service.entity.PaymentRefundOutboxEntry;
import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.enums.PaymentTransactionStatus;
import com.cinema.payment_service.repository.PaymentTransactionRepository;
import com.cinema.payment_service.services.PaymentCustomerRankSettlementOutboxService;
import com.cinema.payment_service.services.PaymentSessionService;
import com.cinema.payment_service.support.GatewayPaymentNotification.Outcome;
import com.cinema.payment_service.support.GatewayPaymentNotification;
import com.cinema.payment_service.support.SepayPaymentGateway;
import com.cinema.payment_service.support.VnpayPaymentGateway.QueryState;
import com.cinema.payment_service.support.VnpayPaymentGateway;
import com.cinema.payment_service.entity.PaymentReconciliation;
import com.cinema.payment_service.repository.PaymentReconciliationRepository;
import com.cinema.payment_service.repository.PaymentRefundOutboxRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientResponseException;

@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentReconciliationWorker {
    public static final String REVIEW_TOPIC = "cinestar.payment.vnpay.reconciliation.review";
    private static final int MAX_ATTEMPTS = 4;

    private static final Duration RECONCILIATION_WINDOW = Duration.ofHours(24);
    private static final String MANUAL_REFUND = "SEPAY_REFUND_REQUIRES_MANUAL_REVIEW";
    private static final int MAX_CONSECUTIVE_ERRORS = 6;
    private static final long MAX_REFUND_WAIT_SECONDS = 24 * 60 * 60;

    private final PaymentReconciliationRepository reconciliation;
    private final PaymentTransactionRepository payments;
    private final PaymentSessionService settlement;
    private final VnpayPaymentGateway vnpayPaymentGateway;
    private final TransactionTemplate transactions;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final SepayPaymentGateway sepayPaymentGateway;
    private final PaymentRefundOutboxRepository refunds;
    private final PaymentCustomerRankSettlementOutboxService settlements;

    @Scheduled(fixedDelay = 1000, scheduler = "paymentReconciliationScheduler")
    public void reconcileVnpayPayments() {
        reconciliation.findDue("VNPAY", LocalDateTime.now())
                .forEach(this::reconcileVnpayPayment);
    }

    void reconcileVnpayPayment(PaymentReconciliation candidate) {
        Attempt attempt = transactions.execute(status -> claim(candidate));
        if (attempt == null) {
            return;
        }
        String reason = "QUERY_UNCONFIRMED";
        try {
            var result = vnpayPaymentGateway.queryCheckout(candidate.getOrderReference(), attempt.checkoutUrl());
            if (result.notification() != null) {
                Outcome outcome = settlement.applyGatewayNotification(result.notification());
                if (outcome == Outcome.RECORDED || outcome == Outcome.ALREADY_PROCESSED) {
                    lockBookingAndReload(candidate, PaymentReconciliation::resolve);
                    return;
                }
                reason = outcome.name();
            } else if (result.state() == QueryState.REVERSED) {
                reason = "TRANSACTION_REVERSED";
            }
        } catch (RuntimeException exception) {
            reason = "QUERY_OR_SETTLEMENT_FAILED";
            log.warn("VNPAY QueryDr failed bookingId={} attempt={} error={}",
                    candidate.getBookingId(), attempt.number(), exception.getClass().getSimpleName());
        }

        String reviewReason = reason;
        lockBookingAndReload(candidate, job -> {
            if (job.getNextQueryAt() == null || job.getAttempts() != attempt.number()) {
                return;
            }
            if (attempt.number() == MAX_ATTEMPTS || "TRANSACTION_REVERSED".equals(reviewReason)) {
                job.review(reviewReason);
            } else {
                job.retry(LocalDateTime.now());
            }
        });
    }

    private Attempt claim(PaymentReconciliation candidate) {
        payments.lockCheckout(candidate.getBookingId());
        var job = reconciliation.findById(candidate.getTransactionId()).orElseThrow();
        LocalDateTime now = LocalDateTime.now();
        if (!"VNPAY".equals(job.getPaymentMethod()) || job.getNextQueryAt() == null
                || job.getNextQueryAt().isAfter(now)) {
            return null;
        }
        var payment = payments.findLockedByOrderInvoiceNumber(job.getOrderReference()).orElseThrow();
        if (!job.getPaymentMethod().equals(payment.getPaymentMethod())) {
            return null;
        }
        if (settled(payment)) {
            job.resolve();
            return null;
        }
        if (job.getAttempts() >= MAX_ATTEMPTS) {
            job.review("QUERY_ATTEMPTS_EXHAUSTED");
            return null;
        }
        return new Attempt(job.claim(now), payment.getPayUrl());
    }

    private boolean settled(PaymentTransaction payment) {
        return switch (payment.getStatus()) {
            case PAID, FAILED, REFUND_PENDING, REFUNDED -> true;
            default -> false;
        };
    }

    private void lockBookingAndReload(PaymentReconciliation candidate, Consumer<PaymentReconciliation> action) {
        transactions.executeWithoutResult(status -> {
            payments.lockCheckout(candidate.getBookingId());
            reconciliation.findById(candidate.getTransactionId()).ifPresent(action);
        });
    }

    @Scheduled(fixedDelay = 5000, scheduler = "paymentReconciliationScheduler")
    public void publishVnpayReviews() {
        reconciliation.findUnpublishedReviews("VNPAY")
                .forEach(candidate -> lockBookingAndReload(candidate, this::publish));
    }

    private void publish(PaymentReconciliation job) {
        if (job.getReviewReason() == null || job.getPublishedAt() != null) {
            return;
        }
        var payment = payments.findLockedByOrderInvoiceNumber(job.getOrderReference()).orElseThrow();
        if (settled(payment)) {
            job.resolve();
            return;
        }
        try {
            String eventId = job.getTransactionId().toString();
            String payload = json.writeValueAsString(Map.of(
                    "eventId", eventId,
                    "bookingId", job.getBookingId(),
                    "orderReference", job.getOrderReference(),
                    "amount", payment.getAmount(),
                    "attempts", job.getAttempts(),
                    "reason", job.getReviewReason()));
            kafka.send(REVIEW_TOPIC, eventId, payload).get(5, TimeUnit.SECONDS);
            job.published(LocalDateTime.now());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            log.warn("VNPAY reconciliation review publish failed transactionId={} error={}",
                    job.getTransactionId(), exception.getClass().getSimpleName());
        }
    }

    private record Attempt(int number, String checkoutUrl) {}

    @Scheduled(fixedDelayString = "${sepay.reconcile-delay-ms:2000}", scheduler = "paymentReconciliationScheduler")
    public void reconcileSepayPayments() {
        if (!sepayPaymentGateway.canReconcile() || !sepayPaymentGateway.isConfigured()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime cutoff = now.minus(RECONCILIATION_WINDOW);
        PaymentTransaction payment = transactions.execute(status -> {
            reconciliation.enqueueMissing(SepayPaymentGateway.METHOD, cutoff);
            return reconciliation.lockNextDue(SepayPaymentGateway.METHOD, now, cutoff)
                    .filter(job -> SepayPaymentGateway.METHOD.equals(job.getPaymentMethod()))
                    .flatMap(job -> payments.findById(job.getTransactionId())
                            .filter(candidate -> job.getPaymentMethod().equals(candidate.getPaymentMethod()))
                            .map(candidate -> {
                        job.scheduleNextQuery(candidate.getExpiresAt().isAfter(now)
                                ? now.plusSeconds(20) : now.plusMinutes(5));
                        return candidate;
                    })).orElse(null);
        });
        if (payment == null) {
            return;
        }

        try {
            List<SepayPaymentGateway.Transfer> transfers = sepayPaymentGateway.findIncomingTransfers(payment);
            List<SepayPaymentGateway.Transfer> exact = transfers.stream()
                    .filter(transfer -> payment.getAmount().compareTo(transfer.amount()) == 0)
                    .filter(transfer -> !transfer.paidAt().isBefore(payment.getTimeCreated().truncatedTo(ChronoUnit.SECONDS)))
                    .toList();
            if (exact.size() != 1) {
                if (!transfers.isEmpty()) {
                    log.warn("SePay payment reconciliation requires review paymentId={} candidates={} exact={}",
                            payment.getId(), transfers.size(), exact.size());
                }
                return;
            }

            SepayPaymentGateway.Transfer transfer = exact.get(0);
            settlement.applyGatewayNotification(new GatewayPaymentNotification(SepayPaymentGateway.METHOD,
                    payment.getOrderInvoiceNumber(), transfer.id().toString(), "SEPAY:" + transfer.id(),
                    transfer.amount(), transfer.paidAt(), true, null, transfer.reference()));
        } catch (RuntimeException exception) {
            log.warn("SePay payment reconciliation deferred paymentId={} errorType={}",
                    payment.getId(), exception.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString = "${sepay.refund-delay-ms:5000}", scheduler = "paymentReconciliationScheduler")
    public void reconcileSepayRefunds() {
        if (!sepayPaymentGateway.canReconcile()) {
            return;
        }
        transactions.executeWithoutResult(status -> refunds.lockNextDue(SepayPaymentGateway.METHOD, Instant.now()).ifPresent(this::advanceSepayRefund));
    }

    private void advanceSepayRefund(PaymentRefundOutboxEntry job) {
        payments.lockCheckout(job.getBookingId());
        PaymentTransaction payment = payments.findById(job.getId()).orElse(null);
        if (payment == null || !SepayPaymentGateway.METHOD.equals(payment.getPaymentMethod())
                || payment.getStatus() != PaymentTransactionStatus.REFUND_PENDING) {
            job.review(null, null, "INVALID_PAYMENT_STATE");
            return;
        }
        Instant now = Instant.now();
        if (!now.isBefore(job.getCreatedAt().plus(RECONCILIATION_WINDOW))) {
            review(job, payment, "RECONCILIATION_TIMEOUT");
            return;
        }

        RefundResponse result;
        try {
            if (payment.getSepayTransactionId() == null) {
                var matches = sepayPaymentGateway.findIncomingTransfers(payment).stream()
                        .filter(transfer -> transfer.amount().compareTo(payment.getAmount()) == 0)
                        .filter(transfer -> transfer.paidAt().equals(payment.getPaidAt()))
                        .toList();
                if (matches.size() == 1) {
                    payment.setSepayTransactionId(matches.get(0).id());
                } else if (matches.size() > 1) {
                    review(job, payment, "AMBIGUOUS_ORIGINAL_TRANSFER");
                } else {
                    defer(job, payment, now);
                }
                return;
            }

            if (job.getRefundProviderReference() == null && !sepayPaymentGateway.canRefund()) {
                review(job, payment, "REFUND_SUBMISSION_DISABLED");
                return;
            }
            result = job.getRefundProviderReference() == null
                    ? sepayPaymentGateway.refund(payment, payment.getRefundAmount(), payment.getRefundReason(), null)
                    : sepayPaymentGateway.queryRefundStatus(job.getRefundProviderReference(), payment.getRefundAmount());
        } catch (RestClientResponseException exception) {
            int status = exception.getStatusCode().value();
            if (status == 400 || status == 401 || status == 403 || status == 409 || status == 422) {
                review(job, payment, "SEPAY_HTTP_" + status);
            } else {
                defer(job, payment, now);
            }
            return;
        } catch (RuntimeException exception) {
            defer(job, payment, now);
            return;
        }

        String refundId = result.getProviderTransactionNumber();
        if (result.completed()) {
            job.complete(refundId, null, result.getTransactionStatus(), now);
            boolean settledPayment = !Boolean.TRUE.equals(payment.getSepayUnappliedTransfer());
            payment.setStatus(PaymentTransactionStatus.REFUNDED);
            payment.setRefundedAt(LocalDateTime.now());
            payment.setFailureReason(null);
            if (settledPayment) {
                settlements.enqueueIfNeeded(payment, payment.getRefundAmount().negate(), "REFUNDED", "sepay");
            }
        } else if (result.processing()) {
            job.waitForStatus(refundId, null, result.getTransactionStatus(), now.plusSeconds(30));
        } else {
            job.review(null, result.getTransactionStatus(), "SEPAY_REFUND_" + result.getTransactionStatus());
            payment.setFailureReason(MANUAL_REFUND);
        }
    }

    private void defer(PaymentRefundOutboxEntry job, PaymentTransaction payment, Instant now) {
        if (job.getConsecutiveErrors() >= 5) {
            review(job, payment, "SEPAY_REFUND_MAX_RETRIES_EXCEEDED");
        } else {
            job.retry(now.plusSeconds(Math.min(300, 15L << (job.getConsecutiveErrors() + 1))), "SEPAY_REFUND_RETRY");
        }
    }

    private void review(PaymentRefundOutboxEntry job, PaymentTransaction payment, String reason) {
        job.review(null, job.getLastTransactionStatus(), reason);
        payment.setFailureReason(MANUAL_REFUND);
        log.warn("SePay refund requires review paymentId={} reason={}", payment.getId(), reason);
    }

    @Scheduled(fixedDelayString = "${cinema.vnpay-refund.poll-ms:1000}", scheduler = "paymentReconciliationScheduler")
    public void reconcileVnpayRefunds() {
        for (int i = 0; i < 10 && !Thread.currentThread().isInterrupted(); i++) {
            RefundClaim claim = transactions.execute(status -> claimNext());
            if (claim == null) {
                return;
            }
            process(claim);
        }
    }

    private RefundClaim claimNext() {
        return refunds.lockNextDue("VNPAY", Instant.now()).map(entry -> {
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
