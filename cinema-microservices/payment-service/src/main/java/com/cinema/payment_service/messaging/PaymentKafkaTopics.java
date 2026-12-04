package com.cinema.payment_service.messaging;

import com.cinema.messaging.PaymentSucceededEvent;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class PaymentKafkaTopics {
    @Bean
    NewTopic paymentSucceededTopic() {
        return TopicBuilder.name(PaymentSucceededEvent.TOPIC).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic paymentSucceededDeadLetterTopic() {
        return TopicBuilder.name(PaymentSucceededEvent.TOPIC + ".dlt").partitions(3).replicas(1).build();
    }
}
