package com.cinema.booking_service.messaging;

import com.cinema.booking_service.grpc.BookingInternalGrpcService;
import com.cinema.messaging.BookingEventJson;
import com.cinema.messaging.PaymentSucceededEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "cinema.booking-events.enabled", havingValue = "true")
@RequiredArgsConstructor
public class PaymentSucceededListener {
    private final BookingInternalGrpcService bookingConfirmation;

    @KafkaListener(topics = PaymentSucceededEvent.TOPIC, groupId = PaymentSucceededEvent.BOOKING_GROUP)
    public void consume(String payload) {
        bookingConfirmation.confirmFromPayment(BookingEventJson.decode(payload, PaymentSucceededEvent.class));
    }
}
