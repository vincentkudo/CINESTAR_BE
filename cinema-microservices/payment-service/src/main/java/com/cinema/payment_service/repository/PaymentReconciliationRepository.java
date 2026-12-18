package com.cinema.payment_service.repository;

import com.cinema.payment_service.entity.PaymentReconciliation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentReconciliationRepository extends JpaRepository<PaymentReconciliation, UUID> {
    @Query(value = """
            SELECT r.* FROM payment_reconciliation r
            WHERE r.payment_method = :method AND r.next_query_at <= :now
            ORDER BY r.next_query_at, r.transaction_id LIMIT 25
            """, nativeQuery = true)
    List<PaymentReconciliation> findDue(@Param("method") String method, @Param("now") LocalDateTime now);

    @Query(value = """
            SELECT r.* FROM payment_reconciliation r
            WHERE r.payment_method = :method AND r.review_reason IS NOT NULL AND r.published_at IS NULL
            ORDER BY r.transaction_id LIMIT 25
            """, nativeQuery = true)
    List<PaymentReconciliation> findUnpublishedReviews(@Param("method") String method);

    @Modifying
    @Query(value = """
            INSERT INTO payment_reconciliation (
                transaction_id, booking_id, order_reference, payment_method, next_query_at, attempts
            )
            SELECT p.id, p.booking_id, p.order_invoice_number, p.payment_method,
                coalesce(p.sepay_next_check_at, p.time_created), 0
            FROM payment_transaction p
            WHERE p.payment_method = :method AND p.status IN ('PENDING', 'EXPIRED') AND p.time_created >= :cutoff
                AND NOT EXISTS (SELECT 1 FROM payment_reconciliation r WHERE r.transaction_id = p.id)
            ORDER BY p.time_created, p.id LIMIT 25
            ON CONFLICT (transaction_id) DO NOTHING
            """, nativeQuery = true)
    int enqueueMissing(@Param("method") String method, @Param("cutoff") LocalDateTime cutoff);

    @Query(value = """
            SELECT r.* FROM payment_reconciliation r JOIN payment_transaction p ON p.id = r.transaction_id
            WHERE r.payment_method = :method AND p.payment_method = r.payment_method AND p.status IN ('PENDING', 'EXPIRED')
                AND p.time_created >= :cutoff AND r.next_query_at <= :now
            ORDER BY r.next_query_at, r.transaction_id LIMIT 1 FOR UPDATE OF r SKIP LOCKED
            """, nativeQuery = true)
    Optional<PaymentReconciliation> lockNextDue(@Param("method") String method,
            @Param("now") LocalDateTime now, @Param("cutoff") LocalDateTime cutoff);
}
