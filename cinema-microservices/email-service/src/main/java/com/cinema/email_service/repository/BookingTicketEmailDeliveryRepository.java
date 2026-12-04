package com.cinema.email_service.repository;

import com.cinema.email_service.entity.BookingTicketEmailDelivery;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface BookingTicketEmailDeliveryRepository extends JpaRepository<BookingTicketEmailDelivery, UUID> {
}
