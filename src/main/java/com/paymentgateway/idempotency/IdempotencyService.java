package com.paymentgateway.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs an operation at most once per Idempotency-Key and replays its response on retries, without ever
 * holding a database transaction open across an external call.
 *
 * <h2>The protocol</h2>
 * <pre>
 *  1. CLAIM     (short tx, committed)  insert the key as IN_PROGRESS with a lease; run operation.prepare()
 *  2. WORK      (no tx)                operation.callExternal(): talk to the provider
 *  3. COMPLETE  (short tx, committed)  operation.complete(); store the response; mark COMPLETED
 * </pre>
 *
 * <h2>What a request finds when it arrives</h2>
 * <table>
 *   <caption>Key states</caption>
 *   <tr><td>no row</td><td>claims it and runs the three phases</td></tr>
 *   <tr><td>different request (hash)</td><td>409 {@link IdempotencyKeyReuseException}</td></tr>
 *   <tr><td>COMPLETED</td><td>replays the stored response, without touching the provider</td></tr>
 *   <tr><td>IN_PROGRESS, lease valid</td><td>409 {@link IdempotentRequestInProgressException}</td></tr>
 *   <tr><td>IN_PROGRESS, lease expired</td><td>takes the key over (attempt + 1) and resumes</td></tr>
 * </table>
 *
 * <h2>Why a second charge cannot happen</h2>
 * <ul>
 *   <li><b>The provider deduplicates.</b> Every attempt for one key sends the same idempotency key to
 *       the provider, so repeating phase 2 after a crash or timeout returns the original result
 *       instead of charging again.</li>
 *   <li><b>The local resource is not recreated.</b> {@code prepare()} runs only for the first claim.
 *       Its resource id is stored on the key and passed to every later attempt.</li>
 *   <li><b>Fencing.</b> Each takeover increments {@code attempt}. Completion only succeeds for the attempt
 *       that still owns the key, so an attempt that stalled past its lease cannot overwrite the attempt
 *       that replaced it. Its completion transaction rolls back entirely.</li>
 *   <li><b>Atomic completion.</b> The effects of {@code complete()} and the COMPLETED marker commit in one
 *       transaction, so "result applied" and "key completed" cannot diverge.</li>
 * </ul>
 *
 * <h2>Failure handling</h2>
 * <ul>
 *   <li>A {@link RuntimeException} from any phase means this attempt is over and nobody else is running
 *       it: the lease is released at once, so the client's retry takes over immediately (no waiting for
 *       the lease to expire), then the exception propagates.</li>
 *   <li>A crash (process killed, or an {@link Error}) cannot clean up. The lease stays held until it
 *       expires; a retry in the meantime gets 409, afterwards it takes over.</li>
 * </ul>
 *
 * <p>Lease timestamps come from the database clock ({@code clock_timestamp()}), not the application
 * servers', so nodes with skewed clocks cannot disagree about whether a lease has expired.
 */
@Service
@EnableConfigurationProperties(IdempotencyProperties.class)
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private static final String COMPLETED = "COMPLETED";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate tx;
    private final long leaseMillis;

    public IdempotencyService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager,
            IdempotencyProperties properties) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.tx = new TransactionTemplate(transactionManager);
        this.leaseMillis = properties.leaseDuration().toMillis();
    }

    /** For operations with no external call: the action and the completion share one transaction. */
    public <T> IdempotentResponse<T> execute(
            String key,
            String method,
            String path,
            Object body,
            Class<T> responseType,
            Supplier<IdempotentResponse<T>> action) {
        return execute(key, method, path, body, responseType, IdempotentOperation.local(action));
    }

    /**
     * @param body the request payload, used only to fingerprint the request (may be null)
     * @throws IdempotencyKeyReuseException the key was used before with a different request
     * @throws IdempotentRequestInProgressException another attempt owns the key right now
     */
    public <T, R> IdempotentResponse<T> execute(
            String key,
            String method,
            String path,
            Object body,
            Class<T> responseType,
            IdempotentOperation<T, R> operation) {
        String requestHash = fingerprint(method, path, body);

        Claim claim = tx.execute(status -> claim(key, requestHash, operation));
        if (claim.replay() != null) {
            return new IdempotentResponse<>(
                    claim.replay().status(), fromJson(claim.replay().body(), responseType), true);
        }

        try {
            R external = operation.callExternal(claim.resourceId(), key); // no transaction is open here
            return tx.execute(status -> complete(key, claim, operation, external));
        } catch (RuntimeException e) {
            release(key, claim.attempt(), e);
            throw e;
        }
    }

    // ---- phase 1 ----

    private Claim claim(String key, String requestHash, IdempotentOperation<?, ?> operation) {
        int inserted = jdbc.update(
                "INSERT INTO idempotency_keys (idempotency_key, request_hash, status, locked_until, attempt, created_at)"
                        + " VALUES (?, ?, 'IN_PROGRESS', clock_timestamp() + (?::bigint * interval '1 millisecond'),"
                        + " 1, clock_timestamp())"
                        + " ON CONFLICT (idempotency_key) DO NOTHING",
                key,
                requestHash,
                leaseMillis);

        if (inserted == 1) {
            // Fresh key. prepare() is inside this transaction, so if it fails the claim never commits.
            UUID resourceId = operation.prepare();
            if (resourceId != null) {
                jdbc.update("UPDATE idempotency_keys SET resource_id = ? WHERE idempotency_key = ?", resourceId, key);
            }
            return new Claim(1, resourceId, null);
        }

        KeyRow row = jdbc
                .query(
                        "SELECT request_hash, status, response_status, response_body, attempt, resource_id,"
                                + " coalesce(locked_until > clock_timestamp(), false) AS lease_valid"
                                + " FROM idempotency_keys WHERE idempotency_key = ?",
                        (rs, i) -> new KeyRow(
                                rs.getString("request_hash"),
                                rs.getString("status"),
                                (Integer) rs.getObject("response_status"),
                                rs.getString("response_body"),
                                rs.getInt("attempt"),
                                rs.getObject("resource_id", UUID.class),
                                rs.getBoolean("lease_valid")),
                        key)
                .stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Idempotency key conflicted but no row was found"));

        if (!row.requestHash().equals(requestHash)) {
            throw new IdempotencyKeyReuseException();
        }
        if (COMPLETED.equals(row.status())) {
            return new Claim(row.attempt(), row.resourceId(), new Stored(row.responseStatus(), row.responseBody()));
        }
        if (row.leaseValid()) {
            throw new IdempotentRequestInProgressException(
                    "A request with this Idempotency-Key is still being processed; retry shortly");
        }

        // The owner's lease has expired: presume it dead and take over. The conditional UPDATE is the
        // arbiter when several requests try at once: it is atomic, so exactly one of them matches.
        List<Claim> taken = jdbc.query(
                "UPDATE idempotency_keys"
                        + " SET locked_until = clock_timestamp() + (?::bigint * interval '1 millisecond'),"
                        + "     attempt = attempt + 1"
                        + " WHERE idempotency_key = ? AND status = 'IN_PROGRESS' AND locked_until <= clock_timestamp()"
                        + " RETURNING attempt, resource_id",
                (rs, i) -> new Claim(rs.getInt("attempt"), rs.getObject("resource_id", UUID.class), null),
                leaseMillis,
                key);
        if (taken.isEmpty()) {
            throw new IdempotentRequestInProgressException(
                    "A request with this Idempotency-Key was just taken over by another request; retry shortly");
        }
        log.info("Recovered an abandoned idempotent request (attempt {})", taken.get(0).attempt());
        return taken.get(0);
    }

    // ---- phase 3 ----

    private <T, R> IdempotentResponse<T> complete(
            String key, Claim claim, IdempotentOperation<T, R> operation, R external) {
        // Verify ownership and lock the row in one step: a takeover must wait for us, or we find we lost.
        List<Integer> owned = jdbc.query(
                "SELECT attempt FROM idempotency_keys"
                        + " WHERE idempotency_key = ? AND attempt = ? AND status = 'IN_PROGRESS' FOR UPDATE",
                (rs, i) -> rs.getInt(1),
                key,
                claim.attempt());
        if (owned.isEmpty()) {
            throw new IdempotentRequestInProgressException(
                    "This request was superseded by a newer attempt; retry with the same Idempotency-Key");
        }

        IdempotentResponse<T> response = operation.complete(claim.resourceId(), external);

        jdbc.update(
                "UPDATE idempotency_keys SET status = 'COMPLETED', response_status = ?, response_body = ?,"
                        + " completed_at = clock_timestamp(), locked_until = NULL"
                        + " WHERE idempotency_key = ? AND attempt = ?",
                response.status(),
                toJson(response.body()),
                key,
                claim.attempt());
        return response;
    }

    /** Ends our lease now so a retry need not wait for it to run out. Best effort: expiry is the backstop. */
    private void release(String key, int attempt, RuntimeException cause) {
        try {
            tx.executeWithoutResult(status -> jdbc.update(
                    "UPDATE idempotency_keys SET locked_until = clock_timestamp()"
                            + " WHERE idempotency_key = ? AND attempt = ? AND status = 'IN_PROGRESS'",
                    key,
                    attempt));
        } catch (RuntimeException releaseFailure) {
            cause.addSuppressed(releaseFailure);
            log.warn("Could not release an idempotency lease; it will expire on its own", releaseFailure);
        }
    }

    // ---- helpers ----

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

    /** replay is non-null when the key is already COMPLETED. */
    private record Claim(int attempt, UUID resourceId, Stored replay) {}

    private record Stored(int status, String body) {}

    private record KeyRow(
            String requestHash,
            String status,
            Integer responseStatus,
            String responseBody,
            int attempt,
            UUID resourceId,
            boolean leaseValid) {}
}
