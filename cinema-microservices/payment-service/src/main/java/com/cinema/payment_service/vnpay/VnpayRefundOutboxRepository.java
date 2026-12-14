package com.cinema.payment_service.vnpay;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import jakarta.persistence.LockModeType;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface VnpayRefundOutboxRepository extends JpaRepository<VnpayRefundOutboxEntry, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from VnpayRefundOutboxEntry r where r.id = :id")
    Optional<VnpayRefundOutboxEntry> findLockedById(UUID id);

    @Query(value = """
            SELECT * FROM vnpay_refund_outbox
            WHERE status IN ('PENDING', 'WAITING', 'PROCESSING') AND next_attempt_at <= :now
            ORDER BY next_attempt_at, id
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<VnpayRefundOutboxEntry> lockNextDue(Instant now);

}
