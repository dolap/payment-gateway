package com.paymentgateway.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class OutboxBackoffTest {

    private static OutboxRelay relay(int maxAttempts, Duration initial, Duration max) {
        return new OutboxRelay(null, null, null, Clock.systemUTC(), 100, maxAttempts, initial, max);
    }

    @Test
    void theWaitDoublesAfterEveryFailureUpToTheCap() {
        OutboxRelay relay = relay(10, Duration.ofSeconds(5), Duration.ofMinutes(5));

        assertThat(relay.backoffFor(1)).isEqualTo(Duration.ofSeconds(5));
        assertThat(relay.backoffFor(2)).isEqualTo(Duration.ofSeconds(10));
        assertThat(relay.backoffFor(3)).isEqualTo(Duration.ofSeconds(20));
        assertThat(relay.backoffFor(6)).isEqualTo(Duration.ofSeconds(160));
        assertThat(relay.backoffFor(7)).isEqualTo(Duration.ofMinutes(5)); // 320s is capped
        assertThat(relay.backoffFor(1_000)).isEqualTo(Duration.ofMinutes(5)); // and never overflows
    }

    @Test
    void nonsenseSettingsAreRefusedAtStartup() {
        assertThatThrownBy(() -> relay(0, Duration.ofSeconds(1), Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-attempts");
        assertThatThrownBy(() -> relay(3, Duration.ofSeconds(10), Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-backoff");
    }
}
