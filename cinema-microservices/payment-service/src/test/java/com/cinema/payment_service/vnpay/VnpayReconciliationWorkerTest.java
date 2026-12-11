package com.cinema.payment_service.vnpay;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.enums.PaymentTransactionStatus;
import com.cinema.payment_service.repository.PaymentTransactionRepository;
import com.cinema.payment_service.services.PaymentSessionService;
import com.cinema.payment_service.support.GatewayPaymentNotification;
import com.cinema.payment_service.support.GatewayPaymentNotification.Outcome;
import com.cinema.payment_service.support.VnpayPaymentGateway;
import com.cinema.payment_service.support.VnpayPaymentGateway.QueryResult;
import com.cinema.payment_service.support.VnpayPaymentGateway.QueryState;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VnpayReconciliationWorkerTest {
    private final VnpayReconciliationRepository reconciliation = mock(VnpayReconciliationRepository.class);
    private final PaymentTransactionRepository payments = mock(PaymentTransactionRepository.class);
    private final PaymentSessionService settlement = mock(PaymentSessionService.class);
    private final VnpayPaymentGateway gateway = mock(VnpayPaymentGateway.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private final PaymentTransaction payment = new PaymentTransaction();
    private VnpayReconciliationWorker worker;
    private VnpayReconciliation job;

    @BeforeEach
    void setUp() {
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        worker = new VnpayReconciliationWorker(reconciliation, payments, settlement, gateway,
                new TransactionTemplate(manager), kafka, new ObjectMapper());
        payment.setId(UUID.randomUUID());
        payment.setBookingId(UUID.randomUUID());
        payment.setOrderInvoiceNumber("PAY-reference");
        payment.setPayUrl("checkout");
        payment.setStatus(PaymentTransactionStatus.EXPIRED);
        payment.setAmount(BigDecimal.TEN);
        payment.setExpiresAt(LocalDateTime.now().minusSeconds(1));
        job = new VnpayReconciliation(payment);
        when(reconciliation.findById(payment.getId())).thenReturn(Optional.of(job));
        when(payments.findLockedByOrderInvoiceNumber("PAY-reference")).thenReturn(Optional.of(payment));
    }

    @Test
    void fourFailedCallsQueueReviewAndKafkaFailureLeavesItPending() {
        when(gateway.queryCheckout("PAY-reference", "checkout")).thenThrow(new IllegalStateException());
        for (int i = 0; i < 4; i++) {
            ReflectionTestUtils.setField(job, "nextQueryAt", payment.getExpiresAt());
            worker.query(job);
        }
        worker.query(job);
        verify(gateway, times(4)).queryCheckout("PAY-reference", "checkout");
        verify(payments, atLeastOnce()).lockCheckout(payment.getBookingId());
        verifyNoInteractions(settlement);
        assertNull(job.getNextQueryAt());
        assertNotNull(job.getReviewReason());

        when(reconciliation.findTop25ByReviewReasonIsNotNullAndPublishedAtIsNullOrderByTransactionIdAsc())
                .thenReturn(List.of(job));
        when(kafka.send(eq(VnpayReconciliationWorker.REVIEW_TOPIC), eq(payment.getId().toString()),
                contains(payment.getBookingId().toString())))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException()),
                        CompletableFuture.<SendResult<String, String>>completedFuture(null));
        worker.publishReview();
        assertNull(job.getPublishedAt());
        worker.publishReview();
        assertNotNull(job.getPublishedAt());
        worker.publishReview();
        verify(kafka, times(2)).send(anyString(), anyString(), anyString());
    }

    @Test
    void confirmedQueryUsesSharedSettlementEvenAfterLinkExpiry() {
        var notification = mock(GatewayPaymentNotification.class);
        when(gateway.queryCheckout("PAY-reference", "checkout"))
                .thenReturn(new QueryResult(QueryState.PAID, notification));
        when(settlement.applyGatewayNotification(notification)).thenReturn(Outcome.RECORDED);
        worker.query(job);
        verify(settlement).applyGatewayNotification(notification);
        assertNull(job.getNextQueryAt());
        assertNull(job.getReviewReason());
    }

    @Test
    void ipnAlreadyRecordedSkipsQuery() {
        payment.setStatus(PaymentTransactionStatus.PAID);
        worker.query(job);
        verifyNoInteractions(gateway, settlement);
        assertNull(job.getNextQueryAt());
    }
}
