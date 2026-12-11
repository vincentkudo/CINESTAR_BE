package com.cinema.payment_service.vnpay;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.repository.PaymentTransactionRepository;
import com.cinema.payment_service.services.PaymentSessionService;
import com.cinema.payment_service.support.GatewayPaymentNotification.Outcome;
import com.cinema.payment_service.support.VnpayPaymentGateway;
import com.cinema.payment_service.support.VnpayPaymentGateway.QueryState;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@Component
@RequiredArgsConstructor
@Slf4j
public class VnpayReconciliationWorker {
    public static final String REVIEW_TOPIC = "cinestar.payment.vnpay.reconciliation.review";
    private static final int MAX_ATTEMPTS = 4;

    private final VnpayReconciliationRepository reconciliation;
    private final PaymentTransactionRepository payments;
    private final PaymentSessionService settlement;
    private final VnpayPaymentGateway gateway;
    private final TransactionTemplate transactions;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;

    @Scheduled(fixedDelay = 1000, scheduler = "vnpayReconciliationScheduler")
    public void queryDue() {
        reconciliation.findTop25ByNextQueryAtLessThanEqualOrderByNextQueryAtAsc(LocalDateTime.now())
                .forEach(this::query);
    }

    void query(VnpayReconciliation candidate) {
        Attempt attempt = transactions.execute(status -> claim(candidate));
        if (attempt == null) {
            return;
        }
        String reason = "QUERY_UNCONFIRMED";
        try {
            var result = gateway.queryCheckout(candidate.getOrderReference(), attempt.checkoutUrl());
            if (result.notification() != null) {
                Outcome outcome = settlement.applyGatewayNotification(result.notification());
                if (outcome == Outcome.RECORDED || outcome == Outcome.ALREADY_PROCESSED) {
                    lockBookingAndReload(candidate, VnpayReconciliation::resolve);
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

    private Attempt claim(VnpayReconciliation candidate) {
        payments.lockCheckout(candidate.getBookingId());
        var job = reconciliation.findById(candidate.getTransactionId()).orElseThrow();
        LocalDateTime now = LocalDateTime.now();
        if (job.getNextQueryAt() == null || job.getNextQueryAt().isAfter(now)) {
            return null;
        }
        var payment = payments.findLockedByOrderInvoiceNumber(job.getOrderReference()).orElseThrow();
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

    private void lockBookingAndReload(VnpayReconciliation candidate, Consumer<VnpayReconciliation> action) {
        transactions.executeWithoutResult(status -> {
            payments.lockCheckout(candidate.getBookingId());
            reconciliation.findById(candidate.getTransactionId()).ifPresent(action);
        });
    }

    @Scheduled(fixedDelay = 5000, scheduler = "vnpayReconciliationScheduler")
    public void publishReview() {
        reconciliation.findTop25ByReviewReasonIsNotNullAndPublishedAtIsNullOrderByTransactionIdAsc()
                .forEach(candidate -> lockBookingAndReload(candidate, this::publish));
    }

    private void publish(VnpayReconciliation job) {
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
}
