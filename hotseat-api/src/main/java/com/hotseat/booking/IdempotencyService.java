package com.hotseat.booking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotseat.config.IdempotencyConflictException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Optional;

@Service
public class IdempotencyService {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public IdempotencyService(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
    }

    public <T> Optional<T> findReplay(String scope, String rawKey, String requestHash, Class<T> responseType) {
        if (rawKey == null || rawKey.isBlank()) {
            return Optional.empty();
        }
        String scopedKey = scopedKey(scope, rawKey);

        Optional<StoredRecord> existing = jdbcClient.sql("""
                        SELECT request_hash, http_status, response_body
                        FROM idempotency_records
                        WHERE idempotency_key = :key
                          AND expires_at > now()
                        """)
                .param("key", scopedKey)
                .query((rs, rowNum) -> new StoredRecord(
                        rs.getString("request_hash"),
                        rs.getInt("http_status"),
                        rs.getString("response_body")
                ))
                .optional();

        if (existing.isEmpty()) {
            return Optional.empty();
        }

        StoredRecord record = existing.get();
        if (!record.requestHash().equals(requestHash)) {
            throw new IdempotencyConflictException(
                    "Idempotency-Key '" + rawKey + "' was already used with a different request payload");
        }

        try {
            return Optional.of(objectMapper.readValue(record.responseBody(), responseType));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize cached idempotency response for key " + rawKey, ex);
        }
    }

    public void store(String scope, String rawKey, String requestHash, int httpStatus, Object responseBody) {
        if (rawKey == null || rawKey.isBlank()) {
            return;
        }
        String scopedKey = scopedKey(scope, rawKey);
        String json;
        try {
            json = objectMapper.writeValueAsString(responseBody);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize idempotency response", ex);
        }

        Instant now = Instant.now();
        Instant expiresAt = now.plus(24, ChronoUnit.HOURS);

        jdbcClient.sql("""
                        INSERT INTO idempotency_records
                            (idempotency_key, request_hash, http_status, response_body, created_at, expires_at)
                        VALUES
                            (:key, :hash, :status, :body, :createdAt, :expiresAt)
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """)
                .param("key", scopedKey)
                .param("hash", requestHash)
                .param("status", httpStatus)
                .param("body", json)
                .param("createdAt", Timestamp.from(now))
                .param("expiresAt", Timestamp.from(expiresAt))
                .update();
    }

    public String hashPayload(String canonicalInput) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(canonicalInput.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 not available", ex);
        }
    }

    private String scopedKey(String scope, String rawKey) {
        String key = scope + ":" + rawKey.trim();
        return key.length() <= 128 ? key : key.substring(0, 128);
    }

    private record StoredRecord(String requestHash, int httpStatus, String responseBody) {
    }
}
