package com.cinema.booking_service.messaging;

import com.cinema.messaging.BookingConfirmedEvent;
import com.cinema.messaging.BookingEventJson;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BookingOutboxEntryTest {
    private final Instant now = Instant.parse("2026-12-04T00:00:00Z");

    @Test
    void schedulesThreeRetriesAndPreservesTheEventId() {
        BookingOutboxEntry entry = entry();
        int[] delays = {5, 10, 20};
        for (int delay : delays) {
            entry.failed(now);
            assertEquals("PENDING", entry.getStatus());
            assertEquals(now.plusSeconds(delay), entry.getNextAttemptAt());
            assertEquals(entry.getId(), BookingEventJson.decode(entry.getPayload()).eventId());
        }
        entry.failed(now);
        assertEquals(4, entry.getAttempts());
        assertEquals("FAILED", entry.getStatus());
        assertNull(entry.getNextAttemptAt());
    }

    @Test
    void acknowledgedRetryPublishesTheOriginalEvent() {
        BookingOutboxEntry entry = entry();
        entry.failed(now);
        entry.published(now.plusSeconds(5));
        assertEquals("PUBLISHED", entry.getStatus());
        assertEquals(now.plusSeconds(5), entry.getPublishedAt());
        assertEquals(2, entry.getAttempts());
        assertNull(entry.getNextAttemptAt());
    }

    private BookingOutboxEntry entry() {
        return new BookingOutboxEntry(new BookingConfirmedEvent(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), BigDecimal.valueOf(100000), 0, 100,
                "demo@example.com", LocalDateTime.of(2026, 12, 4, 10, 0)), now);
    }
}
