package com.cinema.user_service.dto.response;

import java.util.UUID;

public record UserDirectoryEntry(UUID id, String name, String maskedCccd) {}
