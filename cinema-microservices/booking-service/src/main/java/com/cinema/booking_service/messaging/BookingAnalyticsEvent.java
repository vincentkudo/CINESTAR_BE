package com.cinema.booking_service.messaging;

import com.cinema.messaging.BookingConfirmedEvent;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "booking_confirmation_stat", indexes = {
        @Index(name = "idx_booking_confirmation_stat_cinema_time", columnList = "cinema_id,occurred_at")
})
public class BookingAnalyticsEvent implements Persistable<UUID> {
    @Id
    private UUID bookingId;
    @Column(nullable = false)
    private UUID cinemaId;
    @Column(nullable = false)
    private UUID showtimeId;
    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal paidAmount;
    @Column(nullable = false)
    private LocalDateTime occurredAt;

    protected BookingAnalyticsEvent() {
    }

    BookingAnalyticsEvent(BookingConfirmedEvent event) {
        this.bookingId = event.bookingId();
        this.cinemaId = event.cinemaId();
        this.showtimeId = event.showtimeId();
        this.paidAmount = event.paidAmount();
        this.occurredAt = event.occurredAt();
    }

    @Override
    public UUID getId() {
        return bookingId;
    }

    // The repository only writes new, immutable records with an assigned booking ID.
    @Override
    public boolean isNew() {
        return true;
    }
}
