package com.paymentgateway.webhook;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The signing scheme of FakeBank webhooks (modelled on Stripe's): header
 * {@code X-FakeBank-Signature: t=<unix seconds>,v1=<hex>} where {@code v1 = HMAC-SHA256(secret, t + "." + rawBody)}.
 *
 * <ul>
 *   <li>The HMAC covers the <b>raw bytes</b> as received. Re-serialising parsed JSON would not reproduce them.
 *   <li>The timestamp is inside the signed text, so it cannot be changed, and a captured request cannot be
 *       replayed outside the tolerance window. (Replays inside it are caught by event-id deduplication.)
 *   <li>Comparison is constant-time, so response timing does not leak how many leading bytes matched.
 *   <li>Several {@code v1} values are accepted, which is how a provider rotates secrets without downtime.
 * </ul>
 */
public final class WebhookSignature {

    public static final String HEADER = "X-FakeBank-Signature";

    public enum Result {
        VALID,
        MISSING,
        MALFORMED,
        TIMESTAMP_OUTSIDE_TOLERANCE,
        MISMATCH
    }

    private WebhookSignature() {}

    /** The header value a provider would send; used by tests and by anything simulating FakeBank. */
    public static String header(String secret, Instant timestamp, byte[] body) {
        long t = timestamp.getEpochSecond();
        return "t=" + t + ",v1=" + hmacHex(secret, t, body);
    }

    public static Result verify(String header, byte[] body, String secret, Instant now, Duration tolerance) {
        if (header == null || header.isBlank()) {
            return Result.MISSING;
        }
        Long timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            int eq = part.indexOf('=');
            if (eq < 0) {
                return Result.MALFORMED;
            }
            String name = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (name.equals("t")) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    return Result.MALFORMED;
                }
            } else if (name.equals("v1")) {
                signatures.add(value);
            } // unknown schemes (v0, v2, ...) are ignored so the provider can add new ones
        }
        if (timestamp == null || signatures.isEmpty()) {
            return Result.MALFORMED;
        }

        byte[] expected = hmacHex(secret, timestamp, body).getBytes(StandardCharsets.US_ASCII);
        boolean match = false;
        for (String candidate : signatures) {
            // Check every candidate (no early exit) and compare in constant time.
            match |= MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.US_ASCII));
        }
        if (!match) {
            return Result.MISMATCH;
        }
        // After the signature: only an authentic timestamp is worth judging.
        long skew = Math.abs(now.getEpochSecond() - timestamp);
        return skew > tolerance.toSeconds() ? Result.TIMESTAMP_OUTSIDE_TOLERANCE : Result.VALID;
    }

    private static String hmacHex(String secret, long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            mac.update(body);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
