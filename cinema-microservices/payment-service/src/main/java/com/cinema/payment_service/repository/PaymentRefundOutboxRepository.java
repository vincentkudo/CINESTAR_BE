package com.cinema.payment_service.repository;

import com.cinema.payment_service.entity.PaymentRefundOutboxEntry;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRefundOutboxRepository extends JpaRepository<PaymentRefundOutboxEntry, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from PaymentRefundOutboxEntry r where r.id = :id")
    Optional<PaymentRefundOutboxEntry> findLockedById(@Param("id") UUID id);

    @Query(value = """
            SELECT r.* FROM payment_refund_outbox r JOIN payment_transaction p ON p.id = r.payment_transaction_id
            WHERE r.payment_method = :method AND p.payment_method = r.payment_method
                AND r.status IN ('PENDING', 'WAITING', 'PROCESSING')
                AND r.next_attempt_at <= :now
            ORDER BY r.next_attempt_at, r.id
            LIMIT 1 FOR UPDATE OF r SKIP LOCKED
            """, nativeQuery = true)
    Optional<PaymentRefundOutboxEntry> lockNextDue(@Param("method") String method, @Param("now") Instant now);

}
