package com.cinema.payment_service.repository;

import com.cinema.payment_service.entity.PaymentTransaction;
import com.cinema.payment_service.enums.PaymentTransactionStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Collection;
import java.util.UUID;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID> {

    @Query(value = """
            select 1 from pg_advisory_xact_lock(hashtextextended(cast(:bookingId as text), 0))
            """, nativeQuery = true)
    int lockCheckout(UUID bookingId);

    Optional<PaymentTransaction> findFirstByBookingIdOrderByTimeCreatedDesc(UUID bookingId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<PaymentTransaction> findTopByBookingIdOrderByTimeCreatedDesc(UUID bookingId);

    Optional<PaymentTransaction> findFirstByBookingIdAndUserIdOrderByTimeCreatedDesc(UUID bookingId, UUID userId);

    Optional<PaymentTransaction> findFirstByBookingIdAndStatusOrderByTimeCreatedDesc(UUID bookingId,
                                                                                      PaymentTransactionStatus status);

    Optional<PaymentTransaction> findByOrderInvoiceNumber(String orderInvoiceNumber);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from PaymentTransaction t where t.orderInvoiceNumber = :orderInvoiceNumber")
    Optional<PaymentTransaction> findLockedByOrderInvoiceNumber(String orderInvoiceNumber);

    @Query("select t.bookingId from PaymentTransaction t where t.orderInvoiceNumber = :orderInvoiceNumber")
    Optional<UUID> findBookingIdByOrderInvoiceNumber(String orderInvoiceNumber);

    boolean existsByPaymentMethodAndWebhookEventKey(String paymentMethod, String webhookEventKey);

    boolean existsByPaymentMethodAndSepayBankReferenceAndPaidAtAndAmount(
            String paymentMethod, String sepayBankReference, LocalDateTime paidAt, java.math.BigDecimal amount);

    @Query("""
            select count(t) > 0 from PaymentTransaction t
            where t.bookingId = :bookingId and t.id <> :id and t.status in :statuses
            and coalesce(t.sepayUnappliedTransfer, false) = false
            """)
    boolean existsByBookingIdAndIdNotAndStatusIn(
            @Param("bookingId") UUID bookingId, @Param("id") UUID id,
            @Param("statuses") Collection<PaymentTransactionStatus> statuses);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<PaymentTransaction> findAllByStatusAndExpiresAtBefore(PaymentTransactionStatus status,
                                                               LocalDateTime now);

    List<PaymentTransaction> findAllByCinemaIdIsNotNull();

    List<PaymentTransaction> findAllByCinemaIdIn(Collection<UUID> cinemaIds);
}
