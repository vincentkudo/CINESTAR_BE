package com.cinema.booking_service.messaging;

import com.cinema.messaging.BookingConfirmedEvent;
import com.cinema.messaging.BookingEventJson;
import com.cinema.messaging.BookingKafkaErrorHandling;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Import(BookingKafkaErrorHandling.class)
@ConditionalOnProperty(name = "cinema.booking-events.enabled", havingValue = "true")
@RequiredArgsConstructor
public class BookingAnalyticsListener {
    private final BookingAnalyticsEventRepository bookings;

    @Transactional
    @KafkaListener(topics = BookingConfirmedEvent.TOPIC, groupId = BookingConfirmedEvent.ANALYTICS_GROUP)
    public void consume(String payload) {
        BookingConfirmedEvent event = BookingEventJson.decode(payload);
        if (!bookings.existsById(event.bookingId())) {
            bookings.save(new BookingAnalyticsEvent(event));
        }
    }
}
