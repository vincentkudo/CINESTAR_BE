package com.cinema.booking_service.messaging;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface BookingOutboxRepository extends JpaRepository<BookingOutboxEntry, UUID> {
    @Query(value = """
            SELECT * FROM booking_confirmation_outbox
            WHERE status = 'PENDING' AND next_attempt_at <= :now
            ORDER BY next_attempt_at, id
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<BookingOutboxEntry> lockNextDue(Instant now);
}
