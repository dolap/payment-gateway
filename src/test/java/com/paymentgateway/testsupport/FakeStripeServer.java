package com.paymentgateway.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A tiny stand-in for Stripe's {@code POST /v1/payment_intents} with <b>real idempotency semantics</b>:
 * the first request for an {@code Idempotency-Key} creates a charge, and every later request with the same
 * key gets that same response back without creating another. That is what lets tests prove "no double
 * charge": {@link #chargesCreated()} counts actual charges, however many requests arrived.
 *
 * <p>stripe-mock cannot do this (it is stateless) and WireMock would need hand-written state, so this is
 * deliberately small and explicit. Behaviours are switched per test; call {@link #reset()} between tests.
 */
public final class FakeStripeServer {

    private record Stored(int status, String body) {}

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "fake-stripe");
        thread.setDaemon(true);
        return thread;
    });

    private final Map<String, Stored> responsesByKey = new ConcurrentHashMap<>();
    private final List<String> requestKeys = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger charges = new AtomicInteger();
    private final AtomicInteger failuresRemaining = new AtomicInteger();

    private volatile long responseDelayMillis;
    private volatile int failureStatus;
    private volatile String declineCode;

    public FakeStripeServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/v1/payment_intents", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    public String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    // ---- behaviour switches ----

    /**
     * Delay the response <b>after</b> the charge has been created. A client that times out in the
     * meantime does not know the charge exists: the classic "lost response".
     */
    public void respondAfter(long millis) {
        this.responseDelayMillis = millis;
    }

    /** Fail the next {@code count} requests with {@code status}, before creating anything. */
    public void failNext(int count, int status) {
        this.failureStatus = status;
        this.failuresRemaining.set(count);
    }

    /** Decline every new charge with this decline code (HTTP 402, no charge created). */
    public void declineWith(String code) {
        this.declineCode = code;
    }

    public void reset() {
        responsesByKey.clear();
        requestKeys.clear();
        charges.set(0);
        failuresRemaining.set(0);
        responseDelayMillis = 0;
        failureStatus = 0;
        declineCode = null;
    }

    // ---- observations ----

    /** Charges actually created: the number that must never exceed one per payment. */
    public int chargesCreated() {
        return charges.get();
    }

    /** Idempotency keys of every request received, in arrival order, duplicates included. */
    public List<String> requestKeys() {
        synchronized (requestKeys) {
            return List.copyOf(requestKeys);
        }
    }

    public int requestCount() {
        return requestKeys.size();
    }

    /** The id of the charge created for this idempotency key, or null. */
    public String chargeIdFor(String idempotencyKey) {
        Stored stored = responsesByKey.get(idempotencyKey);
        if (stored == null || stored.status() != 200) {
            return null;
        }
        int start = stored.body().indexOf("\"id\":\"") + 6;
        return stored.body().substring(start, stored.body().indexOf('"', start));
    }

    // ---- server ----

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) {
                respond(exchange, 405, "{\"error\":{\"type\":\"invalid_request_error\"}}");
                return;
            }
            exchange.getRequestBody().readAllBytes();
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            requestKeys.add(key);

            if (failuresRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                respond(exchange, failureStatus, "{\"error\":{\"type\":\"api_error\",\"code\":\"simulated\"}}");
                return;
            }

            // One charge per key, even when identical requests arrive at the same instant.
            Stored stored = responsesByKey.computeIfAbsent(key, k -> newResponse());

            if (responseDelayMillis > 0) {
                sleep(responseDelayMillis);
            }
            respond(exchange, stored.status(), stored.body());
        }
    }

    private Stored newResponse() {
        String decline = declineCode;
        if (decline != null) {
            return new Stored(
                    402,
                    "{\"error\":{\"type\":\"card_error\",\"code\":\"card_declined\",\"decline_code\":\""
                            + decline + "\",\"message\":\"Your card was declined.\"}}");
        }
        int n = charges.incrementAndGet();
        return new Stored(
                200, "{\"id\":\"pi_fake_" + n + "\",\"object\":\"payment_intent\",\"status\":\"requires_capture\"}");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        try {
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException clientGone) {
            // The caller timed out and hung up before we answered: exactly the scenario being simulated.
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
