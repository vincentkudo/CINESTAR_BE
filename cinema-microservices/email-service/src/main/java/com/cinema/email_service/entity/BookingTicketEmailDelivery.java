package com.cinema.email_service.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "booking_ticket_email_delivery")
public class BookingTicketEmailDelivery implements Persistable<UUID> {
    @Id
    @Column(name = "booking_id")
    private UUID bookingId;

    @Column(name = "sent_at", nullable = false)
    private Instant sentAt;

    protected BookingTicketEmailDelivery() {
    }

    public BookingTicketEmailDelivery(UUID bookingId) {
        this.bookingId = bookingId;
        this.sentAt = Instant.now();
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
