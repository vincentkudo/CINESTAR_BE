package com.cinema.booking_service.messaging;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface BookingAnalyticsEventRepository extends JpaRepository<BookingAnalyticsEvent, UUID> {
}
