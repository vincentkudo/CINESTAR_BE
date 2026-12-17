package com.cinema.film_service.search;

import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

@Component
@ConditionalOnProperty("film.search.enabled")
class FilmIndexCursor {
    static final String PREFIX = "es1.";
    private final JsonMapper json;
    private final SecretKeySpec key;

    FilmIndexCursor(JsonMapper json, @Value("${film.search.cursor-key}") String encodedKey) {
        this.json = json;
        byte[] secret = Base64.getDecoder().decode(encodedKey);
        if (secret.length < 32) {
            throw new IllegalArgumentException("Film search cursor requires at least 32 random key bytes");
        }
        this.key = new SecretKeySpec(secret, "HmacSHA256");
    }

    String fingerprint(Object query) {
        return encode(sign(json.writeValueAsBytes(query)));
    }

    String encode(Position position) {
        String payload = encode(json.writeValueAsBytes(position));
        return PREFIX + payload + "." + encode(sign(payload.getBytes(StandardCharsets.US_ASCII)));
    }

    Position decode(String token, String fingerprint) {
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length == 3 && MessageDigest.isEqual(Base64.getUrlDecoder().decode(parts[2]),
                    sign(parts[1].getBytes(StandardCharsets.US_ASCII)))) {
                Position position = json.readValue(Base64.getUrlDecoder().decode(parts[1]), Position.class);
                if (fingerprint.equals(position.fingerprint())) {
                    return position;
                }
            }
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException ignored) {
            // Treat invalid cursor contents as a stale or modified cursor.
        }
        throw new BusinessException(ErrorCode.FILM_SEARCH_CURSOR_EXPIRED);
    }

    private byte[] sign(byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(payload);
        } catch (java.security.GeneralSecurityException exception) {
            throw new IllegalStateException("Unable to sign film search cursor", exception);
        }
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    record Position(String pit, String fingerprint, boolean backwards, JsonNode after) {}
}
