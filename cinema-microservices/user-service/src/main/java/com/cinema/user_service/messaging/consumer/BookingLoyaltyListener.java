package com.cinema.user_service.messaging.consumer;

import com.cinema.messaging.BookingConfirmedEvent;
import com.cinema.messaging.BookingEventJson;
import com.cinema.messaging.BookingKafkaErrorHandling;
import org.springframework.context.annotation.Import;
import com.cinema.messaging.LoyaltyPointsSyncEvent;
import com.cinema.user_service.services.LoyaltyPointsSyncService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@Import(BookingKafkaErrorHandling.class)
@ConditionalOnProperty(name = "cinema.booking-events.enabled", havingValue = "true")
@RequiredArgsConstructor
public class BookingLoyaltyListener {
    private final LoyaltyPointsSyncService loyalty;

    @KafkaListener(topics = BookingConfirmedEvent.TOPIC, groupId = BookingConfirmedEvent.LOYALTY_GROUP)
    public void consume(String payload) {
        BookingConfirmedEvent event = BookingEventJson.decode(payload);
        // A legacy payment producer continues to deliver through RabbitMQ.
        if (event.paymentTransactionId() == null
                || (event.loyaltyPointsUsed() == 0 && event.loyaltyPointsEarned() == 0)) {
            return;
        }
        loyalty.apply(new LoyaltyPointsSyncEvent(
                event.eventId(), event.paymentTransactionId(), event.bookingId(), event.userId(),
                event.loyaltyPointsUsed(), event.loyaltyPointsEarned(), "booking-kafka", event.occurredAt()));
    }
}
