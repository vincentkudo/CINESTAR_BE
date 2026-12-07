package com.cinema.cinema_service.dto.response;

import java.util.UUID;

public record CinemaStaffSummary(UUID id, String name, String maskedCccd) {}
