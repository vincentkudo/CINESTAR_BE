package com.cinema.booking_service.messaging;

import com.cinema.messaging.BookingConfirmedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@ConditionalOnProperty(name = "cinema.booking-events.enabled", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class BookingOutboxPublisher {
    private final BookingOutboxRepository repository;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate transactions;

    @Scheduled(fixedDelayString = "${cinema.booking-events.poll-ms:1000}")
    public void publishDue() {
        for (int i = 0; i < 25 && !Thread.currentThread().isInterrupted(); i++) {
            if (!Boolean.TRUE.equals(transactions.execute(status -> publishNext()))) {
                return;
            }
        }
    }

    private boolean publishNext() {
        return repository.lockNextDue(Instant.now()).map(entry -> {
            try {
                kafka.send(BookingConfirmedEvent.TOPIC, entry.getBookingId().toString(), entry.getPayload())
                        .get(10, TimeUnit.SECONDS);
                entry.published(Instant.now());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | TimeoutException | RuntimeException e) {
                entry.failed(Instant.now());
                log.warn("Booking outbox send failed eventId={} attempts={} status={} errorType={}",
                        entry.getId(), entry.getAttempts(), entry.getStatus(), e.getClass().getSimpleName());
            }
            return true;
        }).orElse(false);
    }
}
