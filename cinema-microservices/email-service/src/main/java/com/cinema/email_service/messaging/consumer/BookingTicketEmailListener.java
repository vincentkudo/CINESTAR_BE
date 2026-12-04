package com.cinema.email_service.messaging.consumer;

import com.cinema.dto.request.SendEmailRequest;
import com.cinema.email_service.entity.BookingTicketEmailDelivery;
import com.cinema.email_service.repository.BookingTicketEmailDeliveryRepository;
import com.cinema.email_service.services.EmailService;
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
public class BookingTicketEmailListener {
    private final EmailService email;
    private final BookingTicketEmailDeliveryRepository deliveries;

    @Transactional
    @KafkaListener(topics = BookingConfirmedEvent.TOPIC, groupId = BookingConfirmedEvent.EMAIL_GROUP)
    public void consume(String payload) {
        BookingConfirmedEvent event = BookingEventJson.decode(payload);
        if (event.email() == null || event.email().isBlank()
                || deliveries.existsById(event.bookingId())) {
            return;
        }

        deliveries.saveAndFlush(new BookingTicketEmailDelivery(event.bookingId()));
        email.sendEmailAndWait(new SendEmailRequest(event.email(),
                "CinemaStar - Xác nhận đặt vé", "Đặt vé thành công",
                "Mã đặt vé của bạn: " + event.bookingId()));
    }
}
