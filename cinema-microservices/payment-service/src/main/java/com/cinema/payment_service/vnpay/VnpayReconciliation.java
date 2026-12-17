package com.cinema.payment_service.vnpay;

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
@Table(name = "vnpay_reconciliation", indexes = @Index(columnList = "next_query_at"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class VnpayReconciliation {
    @Id
    private UUID transactionId;
    private UUID bookingId;
    private String orderReference;
    @Column(name = "next_query_at")
    private LocalDateTime nextQueryAt;
    private int attempts;
    private String reviewReason;
    private LocalDateTime publishedAt;

    public VnpayReconciliation(PaymentTransaction transaction) {
        transactionId = transaction.getId();
        bookingId = transaction.getBookingId();
        orderReference = transaction.getOrderInvoiceNumber();
        nextQueryAt = transaction.getExpiresAt();
    }

    int claim(LocalDateTime now) {
        nextQueryAt = now.plusSeconds(20);
        return ++attempts;
    }

    void retry(LocalDateTime now) {
        nextQueryAt = now.plusSeconds(3L * attempts);
    }

    void review(String reason) {
        nextQueryAt = null;
        reviewReason = reason;
    }

    void resolve() {
        nextQueryAt = null;
        reviewReason = null;
    }

    void published(LocalDateTime now) {
        publishedAt = now;
    }
}
