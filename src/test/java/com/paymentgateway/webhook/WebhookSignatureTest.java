package com.paymentgateway.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentgateway.webhook.WebhookSignature.Result;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class WebhookSignatureTest {

    private static final String SECRET = "whsec_unit";
    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");
    private static final Duration TOLERANCE = Duration.ofMinutes(5);
    private static final byte[] BODY = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);

    private static Result verify(String header, byte[] body) {
        return WebhookSignature.verify(header, body, SECRET, NOW, TOLERANCE);
    }

    private static String sign(Instant at, byte[] body) {
        return WebhookSignature.header(SECRET, at, body);
    }

    @Test
    void acceptsAGenuineSignature() {
        assertThat(verify(sign(NOW, BODY), BODY)).isEqualTo(Result.VALID);
    }

    @Test
    void rejectsASignatureMadeWithAnotherSecret() {
        assertThat(verify(WebhookSignature.header("someone-else", NOW, BODY), BODY)).isEqualTo(Result.MISMATCH);
    }

    @Test
    void rejectsABodyThatWasChangedAfterSigning() {
        String header = sign(NOW, BODY);
        byte[] tampered = "{\"id\":\"evt_2\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(verify(header, tampered)).isEqualTo(Result.MISMATCH);
    }

    @Test
    void theTimestampIsSignedSoItCannotBeEditedToDodgeTheReplayWindow() {
        String header = sign(NOW.minus(Duration.ofHours(1)), BODY); // genuine but old
        String forged = header.replaceFirst("t=\\d+", "t=" + NOW.getEpochSecond());
        assertThat(verify(forged, BODY)).isEqualTo(Result.MISMATCH);
    }

    @Test
    void rejectsAGenuineButStaleSignatureAsAReplay() {
        assertThat(verify(sign(NOW.minus(TOLERANCE).minusSeconds(1), BODY), BODY))
                .isEqualTo(Result.TIMESTAMP_OUTSIDE_TOLERANCE);
    }

    @Test
    void rejectsATimestampFromTheFutureToo() {
        assertThat(verify(sign(NOW.plus(TOLERANCE).plusSeconds(1), BODY), BODY))
                .isEqualTo(Result.TIMESTAMP_OUTSIDE_TOLERANCE);
    }

    @Test
    void acceptsATimestampExactlyAtTheEdgeOfTheTolerance() {
        assertThat(verify(sign(NOW.minus(TOLERANCE), BODY), BODY)).isEqualTo(Result.VALID);
    }

    @Test
    void acceptsAnyOfSeveralSignaturesSoSecretsCanBeRotated() {
        String genuine = sign(NOW, BODY);
        String rotated = genuine.replace("v1=", "v1=" + "0".repeat(64) + ",v1=");
        assertThat(verify(rotated, BODY)).isEqualTo(Result.VALID);
    }

    @Test
    void ignoresSchemesItDoesNotKnow() {
        assertThat(verify(sign(NOW, BODY) + ",v2=whatever", BODY)).isEqualTo(Result.VALID);
    }

    @Test
    void aMissingHeaderIsMissing() {
        assertThat(verify(null, BODY)).isEqualTo(Result.MISSING);
        assertThat(verify("  ", BODY)).isEqualTo(Result.MISSING);
    }

    @Test
    void malformedHeadersAreRejectedWithoutThrowing() {
        assertThat(verify("garbage", BODY)).isEqualTo(Result.MALFORMED);
        assertThat(verify("t=abc,v1=00", BODY)).isEqualTo(Result.MALFORMED);
        assertThat(verify("v1=00", BODY)).isEqualTo(Result.MALFORMED); // no timestamp
        assertThat(verify("t=" + NOW.getEpochSecond(), BODY)).isEqualTo(Result.MALFORMED); // no signature
    }

    @Test
    void aSignatureOfTheWrongLengthOrNotHexIsJustAMismatch() {
        long t = NOW.getEpochSecond();
        assertThat(verify("t=" + t + ",v1=abc", BODY)).isEqualTo(Result.MISMATCH);
        assertThat(verify("t=" + t + ",v1=" + "z".repeat(64), BODY)).isEqualTo(Result.MISMATCH);
        assertThat(verify("t=" + t + ",v1=", BODY)).isEqualTo(Result.MISMATCH);
    }

    @Test
    void emptyBodiesAreSignedLikeAnyOther() {
        byte[] empty = new byte[0];
        assertThat(verify(sign(NOW, empty), empty)).isEqualTo(Result.VALID);
    }
}
