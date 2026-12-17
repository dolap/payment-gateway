package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentgateway.outbox.PaymentEventPublisher;
import com.paymentgateway.provider.fakebank.FakeBankLedger;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.RefundRequest;
import com.paymentgateway.provider.stripe.StripeProvider;
import com.paymentgateway.testsupport.FakeStripeServer;
import com.paymentgateway.testsupport.PostgresContainerSupport;
import com.paymentgateway.testsupport.RecordingPaymentEventPublisher;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Full application over real HTTP and real PostgreSQL, with {@link FakeStripeServer} standing in for
 * Stripe. Short provider timeout and lease keep the failure scenarios fast.
 *
 * <p>The sample routing rules apply: USD goes to Stripe (the fake server), EUR and GBP to the fake bank,
 * which is configured here to be instant and never fail.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "gateway.idempotency.lease-duration=3s",
            "gateway.providers.stripe.read-timeout=1s",
            "gateway.providers.fake-bank.min-latency=0ms",
            "gateway.providers.fake-bank.max-latency=0ms",
            "gateway.providers.fake-bank.failure-rate=0",
            // One attempt per request and a breaker that cannot open: these tests pin down the idempotency
            // protocol's behaviour on a single provider failure. Retry and breaker have their own tests.
            "gateway.resilience.call-timeout=2s",
            "gateway.resilience.retry.max-attempts=1",
            "gateway.resilience.circuit-breaker.sliding-window-size=1000",
            "gateway.resilience.circuit-breaker.minimum-calls=1000",
            // Background loops are off so tests drive the outbox relay and the webhook replayer themselves,
            // deterministically. OutboxRelaySchedulerIT proves the timer wiring.
            "gateway.outbox.relay.enabled=false",
            "gateway.webhooks.replay.enabled=false"
        })
@Import(AbstractApiIT.FaultInjection.class)
abstract class AbstractApiIT extends PostgresContainerSupport {

    static final String REPLAYED = "Idempotent-Replayed";
    static final int CONCURRENCY = 8;
    static final FakeStripeServer STRIPE = new FakeStripeServer();

    /** When set, the next Stripe authorize completes at Stripe and then the "process dies". */
    static final AtomicBoolean CRASH_AFTER_NEXT_AUTHORIZE = new AtomicBoolean();

    /** Likewise for the next Stripe capture / refund. */
    static final AtomicBoolean CRASH_AFTER_NEXT_CAPTURE = new AtomicBoolean();

    static final AtomicBoolean CRASH_AFTER_NEXT_REFUND = new AtomicBoolean();

    @DynamicPropertySource
    static void apiProperties(DynamicPropertyRegistry registry) {
        // Only what is not known until runtime. Everything else is in the annotation above, where a subclass
        // can override it (dynamic properties would take precedence over a subclass's own settings).
        registry.add("gateway.providers.stripe.base-url", STRIPE::baseUrl);
    }

    /** Stands in for the process being killed: an Error is not caught by any cleanup in the service. */
    static final class SimulatedCrash extends Error {}

    /** Wraps the real StripeProvider so a test can "kill the process" right after Stripe answered. */
    static final class CrashableProvider implements PaymentProvider {
        private final PaymentProvider delegate;

        CrashableProvider(PaymentProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public boolean deduplicatesByIdempotencyKey() {
            return delegate.deduplicatesByIdempotencyKey();
        }

        @Override
        public ProviderResult authorize(AuthorizeRequest request) {
            ProviderResult result = delegate.authorize(request);
            if (CRASH_AFTER_NEXT_AUTHORIZE.compareAndSet(true, false)) {
                throw new SimulatedCrash();
            }
            return result;
        }

        @Override
        public ProviderResult capture(CaptureRequest request) {
            ProviderResult result = delegate.capture(request);
            if (CRASH_AFTER_NEXT_CAPTURE.compareAndSet(true, false)) {
                throw new SimulatedCrash();
            }
            return result;
        }

        @Override
        public ProviderResult cancel(CancelRequest request) {
            return delegate.cancel(request);
        }

        @Override
        public ProviderResult refund(RefundRequest request) {
            ProviderResult result = delegate.refund(request);
            if (CRASH_AFTER_NEXT_REFUND.compareAndSet(true, false)) {
                throw new SimulatedCrash();
            }
            return result;
        }
    }

    static final RecordingPaymentEventPublisher PUBLISHER = new RecordingPaymentEventPublisher();

    @TestConfiguration(proxyBeanMethods = false)
    static class FaultInjection {
        /** Replaces the logging publisher so tests can see, delay and fail publication. */
        @Bean
        @Primary
        PaymentEventPublisher recordingPublisher() {
            return PUBLISHER;
        }

        @Bean
        static BeanPostProcessor crashableStripe() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    return bean instanceof StripeProvider stripe ? new CrashableProvider(stripe) : bean;
                }
            };
        }
    }

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    FakeBankLedger ledger;

    @Autowired
    ObjectMapper mapper;

    @BeforeEach
    void resetState() {
        jdbc.execute("TRUNCATE payments, idempotency_keys, outbox_events, webhook_events, reconciliation_mismatches");
        ledger.clear();
        PUBLISHER.reset();
        STRIPE.reset();
        CRASH_AFTER_NEXT_AUTHORIZE.set(false);
        CRASH_AFTER_NEXT_CAPTURE.set(false);
        CRASH_AFTER_NEXT_REFUND.set(false);
    }

    // ---------- helpers ----------

    ResponseEntity<String> post(String path, String key, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        if (jsonBody != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(jsonBody, headers), String.class);
    }

    /** Body for POST /payments. */
    static String createBody(long amountMinor, String currency) {
        return "{\"amountMinor\":" + amountMinor + ",\"currency\":\"" + currency
                + "\",\"paymentMethodToken\":\"pm_card_visa\"}";
    }

    /** Body for POST /payments/{id}/refund. */
    static String money(long amountMinor, String currency) {
        return "{\"amountMinor\":" + amountMinor + ",\"currency\":\"" + currency + "\"}";
    }

    static String newKey() {
        return UUID.randomUUID().toString();
    }

    JsonNode json(ResponseEntity<String> response) throws Exception {
        return mapper.readTree(response.getBody());
    }

    String createPayment(long amountMinor) throws Exception {
        ResponseEntity<String> r = post("/payments", newKey(), createBody(amountMinor, "USD"));
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        assertThat(json(r).get("status").asText()).isEqualTo("AUTHORIZED");
        return json(r).get("id").asText();
    }

    String createCapturedPayment(long amountMinor) throws Exception {
        String id = createPayment(amountMinor);
        assertThat(post("/payments/" + id + "/capture", newKey(), null).getStatusCode().value())
                .isEqualTo(200);
        return id;
    }

    void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(25);
        }
    }

    String keyStatus(String key) {
        return jdbc.queryForObject("SELECT status FROM idempotency_keys WHERE idempotency_key = ?", String.class, key);
    }

    int keyAttempt(String key) {
        return jdbc.queryForObject("SELECT attempt FROM idempotency_keys WHERE idempotency_key = ?", Integer.class, key);
    }

    boolean leaseHeld(String key) {
        return jdbc.queryForObject(
                "SELECT coalesce(locked_until > clock_timestamp(), false) FROM idempotency_keys WHERE idempotency_key = ?",
                Boolean.class,
                key);
    }

    /** status, refunded_minor and pending_operation of one payment, straight from the database. */
    java.util.Map<String, Object> row(String paymentId) {
        return jdbc.queryForMap(
                "SELECT status, refunded_minor, pending_operation FROM payments WHERE id = ?::uuid", paymentId);
    }

    int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    long countWithStatus(List<ResponseEntity<String>> responses, int status) {
        return responses.stream().filter(r -> r.getStatusCode().value() == status).count();
    }

    /** Fires {@code n} calls at the same instant from {@code n} threads. */
    List<ResponseEntity<String>> concurrently(int n, IntFunction<ResponseEntity<String>> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            var ready = new CountDownLatch(n);
            var go = new CountDownLatch(1);
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.apply(index);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<ResponseEntity<String>> results = new ArrayList<>();
            for (var f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
