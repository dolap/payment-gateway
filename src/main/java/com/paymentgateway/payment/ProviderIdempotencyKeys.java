package com.paymentgateway.payment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The idempotency key sent to a provider for one operation, derived from the client's key and the
 * operation: {@code capture:<key>}, {@code refund:<key>}.
 *
 * <p>Deriving rather than forwarding means two different operations can never share a provider key (a
 * provider treats a reused key with different parameters as an error, or worse, replays the wrong
 * answer). The derivation is deterministic, so every retry and recovery of one request sends the same
 * key, which is what makes them safe.
 */
final class ProviderIdempotencyKeys {

    /** Stripe's limit; other providers are no stricter in practice. */
    static final int MAX_LENGTH = 255;

    private ProviderIdempotencyKeys() {}

    static String forOperation(String operation, String clientKey) {
        String derived = operation + ":" + clientKey;
        if (derived.length() <= MAX_LENGTH) {
            return derived;
        }
        // A maximum-length client key plus the prefix would be refused by the provider. Hashing keeps it
        // deterministic and collision-resistant.
        return operation + ":" + sha256Hex(clientKey);
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every JVM has SHA-256
        }
    }
}
