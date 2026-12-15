package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Currency;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void holdsMinorUnitsAndCurrency() {
        Money m = Money.of(1050, "USD");

        assertThat(m.minorUnits()).isEqualTo(1050);
        assertThat(m.currency()).isEqualTo(Currency.getInstance("USD"));
        assertThat(m).hasToString("1050 USD");
    }

    @Test
    void equalityIsByValue() {
        assertThat(Money.of(100, "EUR")).isEqualTo(Money.of(100, "EUR"));
        assertThat(Money.of(100, "EUR")).isNotEqualTo(Money.of(101, "EUR"));
        assertThat(Money.of(100, "EUR")).isNotEqualTo(Money.of(100, "USD"));
    }

    @Test
    void allowsZero() {
        assertThat(Money.of(0, "USD").isZero()).isTrue();
        assertThat(Money.of(1, "USD").isZero()).isFalse();
    }

    @Test
    void rejectsNegativeAmounts() {
        assertThatThrownBy(() -> Money.of(-1, "USD")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnknownOrMalformedCurrencyCodes() {
        assertThatThrownBy(() -> Money.of(1, "ZZZ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of(1, "usd")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of(1, "US")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of(1, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void rejectsIsoPseudoCurrencies() {
        assertThatThrownBy(() -> Money.of(1, "XXX")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void addsAndSubtractsExactly() {
        assertThat(Money.of(700, "USD").add(Money.of(300, "USD"))).isEqualTo(Money.of(1000, "USD"));
        assertThat(Money.of(1000, "USD").subtract(Money.of(300, "USD"))).isEqualTo(Money.of(700, "USD"));
        assertThat(Money.of(5, "USD").subtract(Money.of(5, "USD")).isZero()).isTrue();
    }

    @Test
    void subtractingMoreThanHeldIsRejected() {
        assertThatThrownBy(() -> Money.of(5, "USD").subtract(Money.of(6, "USD")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void additionOverflowIsRejectedNotWrapped() {
        assertThatThrownBy(() -> Money.of(Long.MAX_VALUE, "USD").add(Money.of(1, "USD")))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void arithmeticAcrossCurrenciesIsRejected() {
        assertThatThrownBy(() -> Money.of(1, "USD").add(Money.of(1, "EUR")))
                .isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> Money.of(1, "USD").subtract(Money.of(1, "EUR")))
                .isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> Money.of(1, "USD").isGreaterThan(Money.of(1, "EUR")))
                .isInstanceOf(CurrencyMismatchException.class);
    }

    @Test
    void comparesAmountsOfTheSameCurrency() {
        assertThat(Money.of(2, "USD").isGreaterThan(Money.of(1, "USD"))).isTrue();
        assertThat(Money.of(1, "USD").isGreaterThan(Money.of(1, "USD"))).isFalse();
        assertThat(Money.of(1, "USD").isGreaterThan(Money.of(2, "USD"))).isFalse();
    }
}
