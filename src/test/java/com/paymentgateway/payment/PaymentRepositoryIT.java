package com.paymentgateway.payment;

import static com.paymentgateway.payment.PaymentFixtures.AMOUNT;
import static com.paymentgateway.payment.PaymentFixtures.T0;
import static com.paymentgateway.payment.PaymentFixtures.paymentIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.testsupport.PostgresContainerSupport;
import jakarta.persistence.EntityManager;
import java.sql.Timestamp;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Runs the real Flyway migration on real PostgreSQL and checks the entity mapping and DB constraints. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class PaymentRepositoryIT extends PostgresContainerSupport {

    @Autowired
    PaymentRepository repository;

    @Autowired
    EntityManager em;

    @Autowired
    JdbcTemplate jdbc;

    @ParameterizedTest
    @EnumSource(PaymentStatus.class)
    void paymentInEveryStatusSurvivesARoundTrip(PaymentStatus status) {
        Payment saved = repository.saveAndFlush(paymentIn(status));
        em.clear(); // force a real SELECT instead of returning the cached instance

        Payment loaded = repository.findById(saved.id()).orElseThrow();

        assertThat(loaded.status()).isEqualTo(status);
        assertThat(loaded.amount()).isEqualTo(AMOUNT);
        assertThat(loaded.refundedAmount()).isEqualTo(saved.refundedAmount());
        assertThat(loaded.failureReason()).isEqualTo(saved.failureReason());
        assertThat(loaded.provider()).isEqualTo("stripe");
        assertThat(loaded.providerReference()).isEqualTo(saved.providerReference());
        assertThat(loaded.createdAt()).isEqualTo(T0);
        assertThat(loaded.updatedAt()).isEqualTo(T0);
        assertThat(loaded.version()).isNotNull();
    }

    @Test
    void storesMoneyAsMinorUnitsAndIsoCode() {
        Payment saved = repository.saveAndFlush(Payment.create(Money.of(1050, "EUR"), "fake-bank", T0));

        var row = jdbc.queryForMap("SELECT amount_minor, currency FROM payments WHERE id = ?", saved.id());

        assertThat(row).containsEntry("amount_minor", 1050L).containsEntry("currency", "EUR");
    }

    @Test
    void versionIsBumpedOnEveryUpdate() {
        Payment p = repository.saveAndFlush(paymentIn(PaymentStatus.CREATED));
        long v0 = p.version();

        p.authorize("pi_1", PaymentFixtures.T1);
        repository.saveAndFlush(p);

        assertThat(p.version()).isGreaterThan(v0);
    }

    @Test
    void theProviderIsOnlyKnownAfterCreationAndTheReferenceAfterAuthorization() {
        Payment created = repository.saveAndFlush(paymentIn(PaymentStatus.CREATED));
        Payment authorized = repository.saveAndFlush(paymentIn(PaymentStatus.AUTHORIZED));
        em.clear();

        assertThat(repository.findById(created.id()).orElseThrow().providerReference()).isNull();
        assertThat(repository.findById(authorized.id()).orElseThrow().providerReference())
                .isEqualTo(PaymentFixtures.REFERENCE);
    }

    @Test
    void databaseRejectsAProviderReferenceWithoutAProvider() {
        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO payments (id, status, amount_minor, currency, refunded_minor, provider,"
                                + " provider_reference, version, created_at, updated_at)"
                                + " VALUES (?, 'AUTHORIZED', 1000, 'USD', 0, NULL, 'pi_1', 0, ?, ?)",
                        UUID.randomUUID(),
                        Timestamp.from(T0),
                        Timestamp.from(T0)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // --- DB constraints: rows the domain model could never produce must still be refused ---

    static Stream<Arguments> invalidRows() {
        return Stream.of(
                Arguments.of("unknown status", "'BOGUS'", 1000, "'USD'", 0, null),
                Arguments.of("zero amount", "'CREATED'", 0, "'USD'", 0, null),
                Arguments.of("negative amount", "'CREATED'", -5, "'USD'", 0, null),
                Arguments.of("lowercase currency", "'CREATED'", 1000, "'usd'", 0, null),
                Arguments.of("two-letter currency", "'CREATED'", 1000, "'US'", 0, null),
                Arguments.of("refund on a CREATED payment", "'CREATED'", 1000, "'USD'", 100, null),
                Arguments.of("REFUNDED but not fully refunded", "'REFUNDED'", 1000, "'USD'", 999, null),
                Arguments.of("PARTIALLY_REFUNDED with nothing refunded", "'PARTIALLY_REFUNDED'", 1000, "'USD'", 0, null),
                Arguments.of("PARTIALLY_REFUNDED but fully refunded", "'PARTIALLY_REFUNDED'", 1000, "'USD'", 1000, null),
                Arguments.of("refunded more than the amount", "'REFUNDED'", 1000, "'USD'", 1001, null),
                Arguments.of("failure reason on a non-failed payment", "'CAPTURED'", 1000, "'USD'", 0, "oops"));
    }

    @ParameterizedTest(name = "rejects: {0}")
    @MethodSource("invalidRows")
    void databaseRejects(String description, String status, long amountMinor, String currency, long refundedMinor,
            String failureReason) {
        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO payments (id, status, amount_minor, currency, refunded_minor, failure_reason,"
                                + " version, created_at, updated_at) VALUES (?, " + status + ", ?, " + currency
                                + ", ?, ?, 0, ?, ?)",
                        UUID.randomUUID(),
                        amountMinor,
                        refundedMinor,
                        failureReason,
                        Timestamp.from(T0),
                        Timestamp.from(T0)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
