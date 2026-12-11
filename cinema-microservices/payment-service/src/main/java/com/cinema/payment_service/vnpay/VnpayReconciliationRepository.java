package com.cinema.payment_service.vnpay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public interface VnpayReconciliationRepository extends JpaRepository<VnpayReconciliation, UUID> {
    List<VnpayReconciliation> findTop25ByNextQueryAtLessThanEqualOrderByNextQueryAtAsc(LocalDateTime now);

    List<VnpayReconciliation> findTop25ByReviewReasonIsNotNullAndPublishedAtIsNullOrderByTransactionIdAsc();
}
