package com.cinema.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

public final class BookingEventJson {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private BookingEventJson() {
    }

    public static String encode(Record event) {
        try {
            return MAPPER.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode cinema event", e);
        }
    }

    public static BookingConfirmedEvent decode(String payload) {
        return decode(payload, BookingConfirmedEvent.class);
    }

    public static <T extends Record> T decode(String payload, Class<T> eventType) {
        try {
            return MAPPER.readValue(payload, eventType);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid event for " + eventType.getSimpleName(), e);
        }
    }
}
