package com.cinema.payment_service.vnpay;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
class VnpayReconciliationConfiguration {
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler vnpayReconciliationScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("vnpay-reconciliation-");
        return scheduler;
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler vnpayRefundScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("vnpay-refund-");
        return scheduler;
    }

    @Bean
    NewTopic vnpayReconciliationReviewTopic() {
        return TopicBuilder.name(VnpayReconciliationWorker.REVIEW_TOPIC).partitions(3).replicas(1).build();
    }
}
