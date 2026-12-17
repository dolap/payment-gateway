package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentgateway.provider.fakebank.FakeBankLedger;
import com.paymentgateway.reconciliation.Mismatch.Type;
import com.paymentgateway.reconciliation.ProviderReportSource;
import com.paymentgateway.reconciliation.ReconciliationProperties;
import com.paymentgateway.reconciliation.ReconciliationService;
import com.paymentgateway.reconciliation.ReconciliationService.Result;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Reconciliation against real PostgreSQL and FakeBank's ledger. Grace is 0 so freshly made payments are
 * compared at once (the in-flight rules have their own unit tests); the timer is off, tests call it.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "gateway.idempotency.lease-duration=3s",
            "gateway.providers.stripe.read-timeout=1s",
            "gateway.providers.fake-bank.min-latency=0ms",
            "gateway.providers.fake-bank.max-latency=0ms",
            "gateway.providers.fake-bank.failure-rate=0",
            "gateway.resilience.call-timeout=2s",
            "gateway.resilience.retry.max-attempts=1",
            "gateway.resilience.circuit-breaker.sliding-window-size=1000",
            "gateway.resilience.circuit-breaker.minimum-calls=1000",
            "gateway.outbox.relay.enabled=false",
            "gateway.webhooks.replay.enabled=false",
            "gateway.reconciliation.grace=0s"
        })
class ReconciliationIT extends AbstractApiIT {

    @Autowired
    ReconciliationService reconciliation;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    ReconciliationProperties properties;

    @Autowired
    Clock clock;

    private String eurPayment() throws Exception {
        return json(post("/payments", newKey(), createBody(1000, "EUR"))).get("id").asText();
    }

    private String reference(String id) {
        return jdbc.queryForObject("SELECT provider_reference FROM payments WHERE id = ?::uuid", String.class, id);
    }

    private Result run() {
        List<Result> results = reconciliation.runAll();
        return results.stream().filter(r -> r.provider().equals("fake-bank")).findFirst().orElseThrow();
    }

    private int openMismatches() {
        return jdbc.queryForObject("SELECT count(*) FROM reconciliation_mismatches WHERE resolved_at IS NULL", Integer.class);
    }

    private List<String> openTypes() {
        return jdbc.queryForList("SELECT mismatch_type FROM reconciliation_mismatches WHERE resolved_at IS NULL", String.class);
    }

    private FakeBankLedger.Entry with(FakeBankLedger.Entry e, FakeBankLedger.Status status, long amount, long refunded) {
        return new FakeBankLedger.Entry(e.reference(), status, amount, e.currency(), refunded, e.createdAt(), e.updatedAt());
    }

    @Test
    void booksThatAgreeProduceNoMismatches() throws Exception {
        String id = eurPayment();
        post("/payments/" + id + "/capture", newKey(), null);
        post("/payments/" + id + "/refund", newKey(), money(300, "EUR"));
        eurPayment(); // left AUTHORIZED
        createPayment(500); // USD: Stripe has no report source, so it is not reconciled

        Result result = run();

        assertThat(result.compared()).isEqualTo(2);
        assertThat(result.mismatches()).isEmpty();
        assertThat(count("reconciliation_mismatches")).isZero();
    }

    @Test
    void aStatusTheProviderDisagreesWithIsFlagged() throws Exception {
        String id = eurPayment();
        var entry = ledger.get(reference(id));
        ledger.put(with(entry, FakeBankLedger.Status.CAPTURED, entry.amountMinor(), 0)); // bank captured; we never heard

        Result result = run();

        assertThat(result.mismatches()).extracting(m -> m.type()).containsExactly(Type.STATUS_MISMATCH);
        assertThat(result.newlyFlagged()).isEqualTo(1);
        assertThat(openTypes()).containsExactly("STATUS_MISMATCH");
        assertThat(jdbc.queryForObject("SELECT payment_id::text FROM reconciliation_mismatches", String.class)).isEqualTo(id);
    }

    @Test
    void anAmountTheProviderDisagreesWithIsFlagged() throws Exception {
        var entry = ledger.get(reference(eurPayment()));
        ledger.put(with(entry, entry.status(), 999, 0));

        assertThat(run().mismatches()).extracting(m -> m.type()).containsExactly(Type.AMOUNT_MISMATCH);
    }

    @Test
    void aRefundTotalTheProviderDisagreesWithIsFlagged() throws Exception {
        String id = eurPayment();
        post("/payments/" + id + "/capture", newKey(), null);
        post("/payments/" + id + "/refund", newKey(), money(300, "EUR"));
        var entry = ledger.get(reference(id));
        ledger.put(with(entry, entry.status(), entry.amountMinor(), 500)); // the bank refunded more than we know of

        assertThat(run().mismatches()).extracting(m -> m.type()).containsExactly(Type.REFUND_MISMATCH);
    }

    @Test
    void aPaymentTheProviderHasNoRecordOfIsFlagged() throws Exception {
        ledger.remove(reference(eurPayment()));

        assertThat(run().mismatches()).extracting(m -> m.type()).containsExactly(Type.MISSING_AT_PROVIDER);
    }

    @Test
    void aProviderPaymentWeHaveNoRecordOfIsFlagged() {
        Instant now = clock.instant();
        ledger.put(new FakeBankLedger.Entry("fb_ghost", FakeBankLedger.Status.CAPTURED, 4200, "EUR", 0, now, now));

        Result result = run();

        assertThat(result.mismatches()).extracting(m -> m.type()).containsExactly(Type.MISSING_LOCALLY);
        assertThat(jdbc.queryForObject("SELECT payment_id FROM reconciliation_mismatches", String.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT provider_reference FROM reconciliation_mismatches", String.class)).isEqualTo("fb_ghost");
    }

    @Test
    void aPaymentOlderThanTheLookbackIsNotMistakenForMissingLocally() throws Exception {
        String id = eurPayment();
        var entry = ledger.get(reference(id));
        jdbc.update("UPDATE payments SET created_at = now() - interval '3 days' WHERE id = ?::uuid", id);
        // The provider's report window is by ITS creation time, which here is recent: it lists the payment
        // although it is outside ours. We do hold it, so there is nothing to flag.
        ledger.put(entry);

        assertThat(run().mismatches()).isEmpty();
    }

    @Test
    void aPaymentWithAnOperationAwaitingTheProviderIsLeftAlone() throws Exception {
        String id = eurPayment();
        var entry = ledger.get(reference(id));
        ledger.put(with(entry, FakeBankLedger.Status.CAPTURED, entry.amountMinor(), 0));
        jdbc.update("UPDATE payments SET pending_operation = 'CAPTURE' WHERE id = ?::uuid", id);

        assertThat(run().mismatches()).isEmpty();
    }

    @Test
    void theSameMismatchIsRecordedOnceHoweverOftenTheJobRuns() throws Exception {
        ledger.remove(reference(eurPayment()));

        Result first = run();
        Result second = run();
        Result third = run();

        assertThat(first.newlyFlagged()).isEqualTo(1);
        assertThat(second.newlyFlagged()).isZero();
        assertThat(third.newlyFlagged()).isZero();
        assertThat(second.mismatches()).hasSize(1); // still reported as a current mismatch
        assertThat(count("reconciliation_mismatches")).isEqualTo(1);
    }

    @Test
    void aMismatchIsResolvedOnceTheBooksAgreeAgain() throws Exception {
        String id = eurPayment();
        var entry = ledger.get(reference(id));
        ledger.remove(entry.reference());
        run();
        assertThat(openMismatches()).isEqualTo(1);

        ledger.put(entry); // the provider's report catches up
        Result result = run();

        assertThat(result.mismatches()).isEmpty();
        assertThat(result.resolved()).isEqualTo(1);
        assertThat(openMismatches()).isZero();
        assertThat(jdbc.queryForObject("SELECT resolved_at IS NOT NULL FROM reconciliation_mismatches", Boolean.class)).isTrue();
    }

    @Test
    void aReportThatCannotBeReadFlagsNothingAndResolvesNothing() throws Exception {
        ledger.remove(reference(eurPayment()));
        run();
        assertThat(openMismatches()).isEqualTo(1);

        ProviderReportSource broken = new ProviderReportSource() {
            public String provider() { return "fake-bank"; }
            public List<com.paymentgateway.reconciliation.ReportedPayment> fetch(Instant from) {
                throw new IllegalStateException("report endpoint is down");
            }
        };
        var service = new ReconciliationService(List.of(broken), jdbc, transactionManager, properties, clock);

        assertThat(service.runAll()).isEmpty(); // skipped, not "the provider holds nothing"
        assertThat(openMismatches()).as("the earlier flag stays open").isEqualTo(1);
        assertThat(count("reconciliation_mismatches")).isEqualTo(1);
    }
}
