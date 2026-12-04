package com.cinema.booking_service.messaging;

import com.cinema.messaging.BookingConfirmedEvent;
import com.cinema.messaging.BookingKafkaErrorHandling;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
@ConditionalOnProperty(name = "cinema.booking-events.enabled", havingValue = "true")
public class BookingKafkaTopics {
    @Bean
    NewTopic bookingEventsDeadLetterTopic() {
        return TopicBuilder.name(BookingKafkaErrorHandling.DEAD_LETTER_TOPIC).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic bookingEventsTopic() {
        return TopicBuilder.name(BookingConfirmedEvent.TOPIC).partitions(3).replicas(1).build();
    }
}
