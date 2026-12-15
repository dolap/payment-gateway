package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ProviderIdempotencyKeysTest {

    @Test
    void shortKeysAreReadablePerOperationPrefixes() {
        assertThat(ProviderIdempotencyKeys.forOperation("capture", "abc")).isEqualTo("capture:abc");
        assertThat(ProviderIdempotencyKeys.forOperation("refund", "abc")).isEqualTo("refund:abc");
    }

    @Test
    void theSameClientKeyNeverCollidesAcrossOperations() {
        assertThat(ProviderIdempotencyKeys.forOperation("capture", "k"))
                .isNotEqualTo(ProviderIdempotencyKeys.forOperation("refund", "k"));
    }

    @Test
    void theDerivationIsDeterministicSoRetriesSendTheSameKey() {
        assertThat(ProviderIdempotencyKeys.forOperation("refund", "k"))
                .isEqualTo(ProviderIdempotencyKeys.forOperation("refund", "k"));
        String longKey = "x".repeat(255);
        assertThat(ProviderIdempotencyKeys.forOperation("refund", longKey))
                .isEqualTo(ProviderIdempotencyKeys.forOperation("refund", longKey));
    }

    @Test
    void aMaximumLengthClientKeyStillFitsTheProvidersLimit() {
        String key255 = "x".repeat(255);

        String capture = ProviderIdempotencyKeys.forOperation("capture", key255);
        String refund = ProviderIdempotencyKeys.forOperation("refund", key255);

        assertThat(capture.length()).isLessThanOrEqualTo(ProviderIdempotencyKeys.MAX_LENGTH);
        assertThat(refund.length()).isLessThanOrEqualTo(ProviderIdempotencyKeys.MAX_LENGTH);
        assertThat(capture).isNotEqualTo(refund);
    }

    @Test
    void distinctLongKeysStayDistinct() {
        String a = "x".repeat(254) + "a";
        String b = "x".repeat(254) + "b";

        assertThat(ProviderIdempotencyKeys.forOperation("capture", a))
                .isNotEqualTo(ProviderIdempotencyKeys.forOperation("capture", b));
    }

    @Test
    void aKeyThatStillFitsAfterThePrefixIsKeptAsIs() {
        String key = "x".repeat(255 - "capture:".length());

        assertThat(ProviderIdempotencyKeys.forOperation("capture", key)).isEqualTo("capture:" + key);
    }
}
