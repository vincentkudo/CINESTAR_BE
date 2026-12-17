package com.cinema.booking_service.enums;

import java.util.Set;

public enum BookingStatus {
    RESERVED,
    CONFIRMED,
    CANCELLED,
    EXPIRED;

    public static final Set<BookingStatus> SOLD_SEAT_STATUSES = Set.of(CONFIRMED);
    public static final Set<BookingStatus> HELD_SEAT_STATUSES = Set.of(RESERVED);
}

