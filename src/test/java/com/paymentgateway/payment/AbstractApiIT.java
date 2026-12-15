package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.RefundRequest;
import com.paymentgateway.provider.stripe.StripeProvider;
import com.paymentgateway.testsupport.FakeStripeServer;
import com.paymentgateway.testsupport.PostgresContainerSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntFunction;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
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
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AbstractApiIT.FaultInjection.class)
abstract class AbstractApiIT extends PostgresContainerSupport {

    static final String REPLAYED = "Idempotent-Replayed";
    static final int CONCURRENCY = 8;
    static final FakeStripeServer STRIPE = new FakeStripeServer();

    /** When set, the next Stripe authorize completes at Stripe and then the "process dies". */
    static final AtomicBoolean CRASH_AFTER_NEXT_AUTHORIZE = new AtomicBoolean();

    @DynamicPropertySource
    static void apiProperties(DynamicPropertyRegistry registry) {
        registry.add("gateway.providers.stripe.base-url", STRIPE::baseUrl);
        registry.add("gateway.providers.stripe.read-timeout", () -> "1s");
        registry.add("gateway.idempotency.lease-duration", () -> "3s");
        registry.add("gateway.providers.fake-bank.min-latency", () -> "0ms");
        registry.add("gateway.providers.fake-bank.max-latency", () -> "0ms");
        registry.add("gateway.providers.fake-bank.failure-rate", () -> "0");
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
        public ProviderResult authorize(AuthorizeRequest request) {
            ProviderResult result = delegate.authorize(request);
            if (CRASH_AFTER_NEXT_AUTHORIZE.compareAndSet(true, false)) {
                throw new SimulatedCrash();
            }
            return result;
        }

        @Override
        public ProviderResult capture(CaptureRequest request) {
            return delegate.capture(request);
        }

        @Override
        public ProviderResult cancel(CancelRequest request) {
            return delegate.cancel(request);
        }

        @Override
        public ProviderResult refund(RefundRequest request) {
            return delegate.refund(request);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FaultInjection {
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
    ObjectMapper mapper;

    @BeforeEach
    void resetState() {
        jdbc.execute("TRUNCATE payments, idempotency_keys");
        STRIPE.reset();
        CRASH_AFTER_NEXT_AUTHORIZE.set(false);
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
