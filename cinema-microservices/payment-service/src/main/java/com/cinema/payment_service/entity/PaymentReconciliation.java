package com.cinema.payment_service.entity;

import com.cinema.payment_service.entity.PaymentTransaction;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "payment_reconciliation", indexes =
        @Index(name = "idx_payment_reconciliation_due", columnList = "payment_method,next_query_at"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentReconciliation {
    @Id
    private UUID transactionId;
    private UUID bookingId;
    private String orderReference;
    @Column(name = "payment_method", length = 40, updatable = false)
    private String paymentMethod;
    @Column(name = "next_query_at")
    private LocalDateTime nextQueryAt;
    private int attempts;
    private String reviewReason;
    private LocalDateTime publishedAt;

    public PaymentReconciliation(PaymentTransaction transaction) {
        transactionId = transaction.getId();
        bookingId = transaction.getBookingId();
        orderReference = transaction.getOrderInvoiceNumber();
        paymentMethod = transaction.getPaymentMethod();
        nextQueryAt = transaction.getExpiresAt();
    }

    public int claim(LocalDateTime now) {
        nextQueryAt = now.plusSeconds(20);
        return ++attempts;
    }

    public void scheduleNextQuery(LocalDateTime nextQueryAt) {
        this.nextQueryAt = nextQueryAt;
    }

    public void retry(LocalDateTime now) {
        nextQueryAt = now.plusSeconds(3L * attempts);
    }

    public void review(String reason) {
        nextQueryAt = null;
        reviewReason = reason;
    }

    public void resolve() {
        nextQueryAt = null;
        reviewReason = null;
    }

    public void published(LocalDateTime now) {
        publishedAt = now;
    }
}
