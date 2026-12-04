package com.cinema.payment_service.messaging;

import com.cinema.messaging.BookingEventJson;
import com.cinema.messaging.PaymentSucceededEvent;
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
@Table(name = "payment_succeeded_outbox", indexes = {
        @Index(name = "idx_payment_succeeded_due", columnList = "status,next_attempt_at")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentSucceededOutboxEntry {
    @Id
    private UUID id;
    @Column(nullable = false, unique = true)
    private UUID bookingId;
    @Column(nullable = false, columnDefinition = "text")
    private String payload;
    @Column(nullable = false)
    private String status;
    @Column(nullable = false)
    private int attempts;
    private Instant nextAttemptAt;
    private Instant publishedAt;

    public PaymentSucceededOutboxEntry(PaymentSucceededEvent event, Instant now) {
        id = event.paymentTransactionId();
        bookingId = event.bookingId();
        payload = BookingEventJson.encode(event);
        status = "PENDING";
        nextAttemptAt = now;
    }

    void published(Instant now) {
        attempts++;
        status = "PUBLISHED";
        publishedAt = now;
        nextAttemptAt = null;
    }

    void failed(Instant now) {
        attempts++;
        if (attempts >= 4) {
            status = "FAILED";
            nextAttemptAt = null;
        } else {
            nextAttemptAt = now.plusSeconds(5L << (attempts - 1));
        }
    }
}
