package com.cinema.payment_service.messaging;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PaymentSucceededOutboxRepository extends JpaRepository<PaymentSucceededOutboxEntry, UUID> {
    Optional<PaymentSucceededOutboxEntry> findByBookingId(UUID bookingId);

    @Query(value = """
            SELECT * FROM payment_succeeded_outbox
            WHERE status = 'PENDING' AND next_attempt_at <= :now
            ORDER BY next_attempt_at, id
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<PaymentSucceededOutboxEntry> lockNextDue(Instant now);
}
