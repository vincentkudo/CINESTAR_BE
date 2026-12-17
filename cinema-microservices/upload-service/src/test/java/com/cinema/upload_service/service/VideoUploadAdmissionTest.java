package com.cinema.upload_service.service;

import com.cinema.upload_service.config.UploadProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoUploadAdmissionTest {
    @Test
    void tenSessionsRotateThroughFourWriterSlots() {
        var admission = new VideoUploadAdmission(new UploadProperties());
        List<UUID> sessions = IntStream.range(0, 10).mapToObj(i -> UUID.randomUUID()).toList();
        assertEquals(4, sessions.stream().filter(admission::tryStart).count());
        assertFalse(admission.tryStart(sessions.get(0)));
        admission.finish(sessions.get(0));
        assertFalse(admission.tryStart(sessions.get(9)));
        assertTrue(admission.tryStart(sessions.get(4)));
        assertFalse(admission.tryStart(sessions.get(5)));
    }
    @Test
    void aReservationConsumesOneOfFourSlotsUntilPutStarts() {
        var admission = new VideoUploadAdmission(new UploadProperties());
        List<UUID> sessions = IntStream.range(0, 5).mapToObj(i -> UUID.randomUUID()).toList();
        assertEquals(4, sessions.stream().filter(admission::reserve).count());
        assertTrue(admission.tryStart(sessions.get(0)));
        assertFalse(admission.reserve(sessions.get(4)));
        admission.finish(sessions.get(0));
        assertTrue(admission.reserve(sessions.get(4)));
    }
}
