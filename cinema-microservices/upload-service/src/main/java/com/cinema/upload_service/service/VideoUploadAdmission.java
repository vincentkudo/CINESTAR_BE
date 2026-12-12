package com.cinema.upload_service.service;

import com.cinema.upload_service.config.UploadProperties;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.UUID;

@Component
public class VideoUploadAdmission {
    private final int limit;
    private final int queueLimit;
    private final Map<UUID, Long> waiting = new LinkedHashMap<>();
    private final Map<UUID, Long> reserved = new LinkedHashMap<>();
    private final Set<UUID> writing = new HashSet<>();

    public VideoUploadAdmission(UploadProperties properties) {
        limit = properties.getVideoMaxWriters();
        queueLimit = properties.getVideoMaxSessions();
    }

    public synchronized boolean reserve(UUID sessionId) {
        long now = System.nanoTime();
        expireReservations(now);
        if (reserved.containsKey(sessionId)) return true;
        if (!takeTurn(sessionId, now)) return false;
        reserved.put(sessionId, now);
        return true;
    }

    public synchronized boolean tryStart(UUID sessionId) {
        long now = System.nanoTime();
        expireReservations(now);
        if (reserved.remove(sessionId) != null) return writing.add(sessionId);
        return takeTurn(sessionId, now) && writing.add(sessionId);
    }

    private void expireReservations(long now) {
        reserved.values().removeIf(createdAt -> now - createdAt > TimeUnit.SECONDS.toNanos(15));
    }

    private boolean takeTurn(UUID sessionId, long now) {
        waiting.values().removeIf(lastSeen -> now - lastSeen > TimeUnit.SECONDS.toNanos(15));
        if (writing.contains(sessionId)) return false;
        if (waiting.size() < queueLimit || waiting.containsKey(sessionId)) waiting.put(sessionId, now);
        if (writing.size() + reserved.size() >= limit || waiting.isEmpty()
                || !waiting.keySet().iterator().next().equals(sessionId)) return false;
        waiting.remove(sessionId);
        return true;
    }

    public synchronized void finish(UUID sessionId) {
        writing.remove(sessionId);
    }
}
