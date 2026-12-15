package com.paymentgateway.payment;

import static com.paymentgateway.payment.PaymentStatus.AUTHORIZED;
import static com.paymentgateway.payment.PaymentStatus.CANCELED;
import static com.paymentgateway.payment.PaymentStatus.CAPTURED;
import static com.paymentgateway.payment.PaymentStatus.CREATED;
import static com.paymentgateway.payment.PaymentStatus.FAILED;
import static com.paymentgateway.payment.PaymentStatus.PARTIALLY_REFUNDED;
import static com.paymentgateway.payment.PaymentStatus.REFUNDED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Checks the full status x status matrix against a table written out independently of the
 * production code, so a wrong edge in {@link PaymentStatus} cannot pass by mirroring itself.
 */
class PaymentStatusTest {

    private static final Map<PaymentStatus, Set<PaymentStatus>> VALID = Map.of(
            CREATED, Set.of(AUTHORIZED, FAILED, CANCELED),
            AUTHORIZED, Set.of(CAPTURED, FAILED, CANCELED),
            CAPTURED, Set.of(PARTIALLY_REFUNDED, REFUNDED),
            PARTIALLY_REFUNDED, Set.of(PARTIALLY_REFUNDED, REFUNDED),
            REFUNDED, Set.of(),
            FAILED, Set.of(),
            CANCELED, Set.of());

    static Stream<Arguments> everyPair() {
        return EnumSet.allOf(PaymentStatus.class).stream()
                .flatMap(from -> EnumSet.allOf(PaymentStatus.class).stream()
                        .map(to -> Arguments.of(from, to, VALID.get(from).contains(to))));
    }

    @ParameterizedTest(name = "{0} -> {1} allowed={2}")
    @MethodSource("everyPair")
    void transitionMatrix(PaymentStatus from, PaymentStatus to, boolean allowed) {
        assertThat(from.canTransitionTo(to)).isEqualTo(allowed);
    }

    @ParameterizedTest
    @EnumSource(PaymentStatus.class)
    void allowedTargetsMatchTheTable(PaymentStatus from) {
        assertThat(from.allowedTargets()).containsExactlyInAnyOrderElementsOf(VALID.get(from));
    }

    @Test
    void terminalStatesAreExactlyRefundedFailedAndCanceled() {
        assertThat(EnumSet.allOf(PaymentStatus.class).stream().filter(PaymentStatus::isTerminal))
                .containsExactlyInAnyOrder(REFUNDED, FAILED, CANCELED);
    }
}
