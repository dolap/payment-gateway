package com.paymentgateway.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Runs an operation at most once per Idempotency-Key and replays its response on retries.
 *
 * <h2>How concurrent duplicates are handled</h2>
 * Everything happens in <b>one database transaction</b>:
 * <ol>
 *   <li>Claim the key with {@code INSERT ... ON CONFLICT DO NOTHING}. The primary-key index makes
 *       this atomic: exactly one transaction can insert a given key.</li>
 *   <li>If a concurrent transaction has inserted the same key but not yet committed, PostgreSQL
 *       makes our INSERT <i>wait</i> for it. There is no polling, no "in progress" flag and no
 *       application-level lock.</li>
 *   <li>Winner: runs the business operation, stores the response on the key's row, commits.
 *       The business changes and the stored response become visible together.</li>
 *   <li>Waiting duplicate: once the winner commits, its INSERT affects 0 rows; it reads the stored
 *       response and replays it without running the operation.</li>
 *   <li>If the winner fails and rolls back, the claim disappears with it; a waiting duplicate's
 *       INSERT then succeeds and it becomes the new winner. A crash cannot leave a key stuck.</li>
 * </ol>
 * This relies on READ COMMITTED (PostgreSQL's default): after the INSERT reports a conflict, the next
 * statement must see the winner's committed row.
 *
 * <p>Trade-off: the transaction (and its connection) is held while the operation runs. That is fine for
 * short local work; an operation that makes slow external calls would instead need a committed
 * IN_PROGRESS record with a lease/timeout.
 *
 * <p>Failed operations (any exception) are rolled back, so they do not consume the key: a retry executes
 * again. Only successful responses are stored and replayed.
 */
@Service
public class IdempotencyService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public IdempotencyService(JdbcTemplate jdbc, ObjectMapper objectMapper, Clock clock) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /**
     * @param body the request payload, used only to fingerprint the request (may be null)
     * @param action the business operation; runs inside this method's transaction, at most once per key
     * @throws IdempotencyKeyReuseException if the key was used before with a different request
     */
    @Transactional
    public <T> IdempotentResponse<T> execute(
            String key,
            String method,
            String path,
            Object body,
            Class<T> responseType,
            Supplier<IdempotentResponse<T>> action) {
        String requestHash = fingerprint(method, path, body);

        int claimed = jdbc.update(
                "INSERT INTO idempotency_keys (idempotency_key, request_hash, created_at) VALUES (?, ?, ?)"
                        + " ON CONFLICT (idempotency_key) DO NOTHING",
                key,
                requestHash,
                Timestamp.from(clock.instant()));

        if (claimed == 1) {
            IdempotentResponse<T> response = action.get();
            jdbc.update(
                    "UPDATE idempotency_keys SET response_status = ?, response_body = ?, completed_at = ?"
                            + " WHERE idempotency_key = ?",
                    response.status(),
                    toJson(response.body()),
                    Timestamp.from(clock.instant()),
                    key);
            return response;
        }
        return replay(key, requestHash, responseType);
    }

    private <T> IdempotentResponse<T> replay(String key, String requestHash, Class<T> responseType) {
        List<StoredResponse> rows = jdbc.query(
                "SELECT request_hash, response_status, response_body FROM idempotency_keys WHERE idempotency_key = ?",
                (rs, i) -> new StoredResponse(rs.getString(1), (Integer) rs.getObject(2), rs.getString(3)),
                key);
        if (rows.isEmpty()) {
            // The conflicting row was visible to the INSERT, so it must be visible now. Never expected.
            throw new IllegalStateException("Idempotency key conflicted but no row was found");
        }
        StoredResponse stored = rows.get(0);
        if (!stored.requestHash().equals(requestHash)) {
            throw new IdempotencyKeyReuseException();
        }
        if (stored.status() == null || stored.body() == null) {
            // Claim and completion share a transaction, so a committed row is always complete.
            throw new IllegalStateException("Idempotency key is claimed but has no stored response");
        }
        return new IdempotentResponse<>(stored.status(), fromJson(stored.body(), responseType), true);
    }

    /** Same method + path + (canonicalised) body means "the same request". */
    private String fingerprint(String method, String path, Object body) {
        String canonicalBody = body == null ? "" : toJson(body);
        String material = method + " " + path + "\n" + canonicalBody;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JVM spec", e);
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise value for idempotency storage", e);
        }
    }

    private <T> T fromJson(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot read stored idempotent response", e);
        }
    }

    private record StoredResponse(String requestHash, Integer status, String body) {}
}
