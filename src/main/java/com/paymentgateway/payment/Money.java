package com.paymentgateway.payment;

import jakarta.persistence.Embeddable;
import java.util.Currency;
import java.util.Objects;

/**
 * An amount of money in the currency's minor units (e.g. cents for USD) plus an ISO 4217 currency.
 *
 * <p>Always an integer count of minor units, never a floating-point number. Never negative: a debt
 * or a "refund of -5" is a modelling error here, not a value. Arithmetic is exact and only allowed
 * between amounts of the same currency.
 */
@Embeddable
public record Money(long minorUnits, Currency currency) {

    public Money {
        Objects.requireNonNull(currency, "currency");
        if (minorUnits < 0) {
            throw new IllegalArgumentException("Money must not be negative: " + minorUnits);
        }
        if (currency.getDefaultFractionDigits() < 0) {
            // ISO "no currency" pseudo-codes such as XXX or XTS.
            throw new IllegalArgumentException("Not a transactional currency: " + currency);
        }
    }

    public static Money of(long minorUnits, String currencyCode) {
        Objects.requireNonNull(currencyCode, "currencyCode");
        return new Money(minorUnits, Currency.getInstance(currencyCode));
    }

    public Money add(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(minorUnits, other.minorUnits), currency);
    }

    public Money subtract(Money other) {
        requireSameCurrency(other);
        if (other.minorUnits > minorUnits) {
            throw new IllegalArgumentException("Cannot subtract " + other + " from " + this);
        }
        return new Money(minorUnits - other.minorUnits, currency);
    }

    public boolean isZero() {
        return minorUnits == 0;
    }

    public boolean isGreaterThan(Money other) {
        requireSameCurrency(other);
        return minorUnits > other.minorUnits;
    }

    private void requireSameCurrency(Money other) {
        if (!currency.equals(other.currency)) {
            throw new CurrencyMismatchException(currency, other.currency);
        }
    }

    @Override
    public String toString() {
        return minorUnits + " " + currency.getCurrencyCode();
    }
}
