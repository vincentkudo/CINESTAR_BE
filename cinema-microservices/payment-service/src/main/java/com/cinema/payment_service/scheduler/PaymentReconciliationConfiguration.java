package com.cinema.payment_service.scheduler;


import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
class PaymentReconciliationConfiguration {
    @Bean
    SmartInitializingSingleton migrateLegacyRefundJobs(JdbcTemplate jdbc) {
        return () -> jdbc.execute("""
                DO $$
                BEGIN
                    IF EXISTS (
                        SELECT 1 FROM pg_attribute
                        WHERE attrelid = 'payment_refund_outbox'::regclass
                          AND attname = 'next_attempt_at' AND attnotnull
                    ) THEN
                        ALTER TABLE payment_refund_outbox ALTER COLUMN next_attempt_at DROP NOT NULL;
                    END IF;

                    IF to_regclass('sepay_refund_outbox') IS NOT NULL THEN
                        INSERT INTO payment_refund_outbox (
                            id, payment_transaction_id, payment_method, booking_id, reason, status, attempts,
                            consecutive_errors, next_attempt_at, refund_provider_reference,
                            last_error, created_at
                        )
                        SELECT r.id, r.id, p.payment_method, r.booking_id,
                            left(coalesce(p.refund_reason, 'SEPAY_REFUND'), 80),
                            CASE
                                WHEN r.next_attempt_at IS NULL AND r.outcome = 'SUCCEEDED' THEN 'COMPLETED'
                                WHEN r.next_attempt_at IS NULL THEN 'REVIEW'
                                WHEN r.provider_refund_id IS NOT NULL THEN 'WAITING'
                                ELSE 'PENDING'
                            END,
                            0, r.errors, r.next_attempt_at, r.provider_refund_id,
                            r.outcome, r.created_at
                        FROM sepay_refund_outbox r
                        JOIN payment_transaction p ON p.id = r.id AND p.payment_method = 'SEPAY'
                        ON CONFLICT DO NOTHING;
                    END IF;
                END;
                $$;
                """);
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler paymentReconciliationScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(5);
        scheduler.setThreadNamePrefix("payment-reconciliation-");
        return scheduler;
    }

    @Bean
    NewTopic vnpayReconciliationReviewTopic() {
        return TopicBuilder.name(PaymentReconciliationWorker.REVIEW_TOPIC).partitions(3).replicas(1).build();
    }
}
