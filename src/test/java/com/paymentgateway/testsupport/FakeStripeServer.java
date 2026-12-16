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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
    private final AtomicInteger delaysRemaining = new AtomicInteger();
    private volatile long delayedResponseMillis;
    private final AtomicInteger captures = new AtomicInteger();
    private final AtomicInteger refunds = new AtomicInteger();
    private final AtomicLong refundedMinor = new AtomicLong();
    private final Set<String> capturedIntents = ConcurrentHashMap.newKeySet();

    private volatile long responseDelayMillis;
    private volatile int failureStatus;
    private volatile String failureCode = "simulated";
    private volatile String declineCode;

    public FakeStripeServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/v1/payment_intents", this::handle); // create and capture
        server.createContext("/v1/refunds", this::handle);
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

    /**
     * Delay only the next {@code count} responses by {@code millis}, after their effect has happened. A
     * retry that follows is answered at once, from the record of the first call.
     */
    public void delayNext(int count, long millis) {
        this.delayedResponseMillis = millis;
        this.delaysRemaining.set(count);
    }

    /** Fail the next {@code count} requests with {@code status}, before creating anything. */
    public void failNext(int count, int status) {
        failNext(count, status, "simulated");
    }

    /** As {@link #failNext(int, int)}, with the Stripe error code in the body (e.g. charge_already_refunded). */
    public void failNext(int count, int status, String errorCode) {
        this.failureStatus = status;
        this.failureCode = errorCode;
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
        captures.set(0);
        refunds.set(0);
        refundedMinor.set(0);
        capturedIntents.clear();
        delaysRemaining.set(0);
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

    /** Captures actually applied: must never exceed one per payment. */
    public int capturesApplied() {
        return captures.get();
    }

    /** Refunds actually created, however many requests arrived. */
    public int refundsCreated() {
        return refunds.get();
    }

    /** Sum of every refund created: must never exceed what was captured. */
    public long refundedMinorTotal() {
        return refundedMinor.get();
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
            String path = exchange.getRequestURI().getPath();
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            requestKeys.add(key);

            if (failuresRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                respond(exchange, failureStatus, "{\"error\":{\"type\":\"api_error\",\"code\":\"" + failureCode + "\"}}");
                return;
            }

            // One effect per key, even when identical requests arrive at the same instant.
            Stored stored = responsesByKey.computeIfAbsent(key, k -> newResponse(path, form));

            if (delaysRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                sleep(delayedResponseMillis);
            } else if (responseDelayMillis > 0) {
                sleep(responseDelayMillis);
            }
            respond(exchange, stored.status(), stored.body());
        }
    }

    private Stored newResponse(String path, String form) {
        if (path.equals("/v1/refunds")) {
            return newRefund(form);
        }
        if (path.endsWith("/capture")) {
            return newCapture(path.split("/")[3]);
        }
        return newCharge();
    }

    /** Like Stripe: capturing an intent that is already captured, under a different key, is a 400. */
    private Stored newCapture(String intentId) {
        if (!capturedIntents.add(intentId)) {
            return new Stored(
                    400, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"payment_intent_unexpected_state\"}}");
        }
        captures.incrementAndGet();
        return new Stored(200, "{\"id\":\"" + intentId + "\",\"object\":\"payment_intent\",\"status\":\"succeeded\"}");
    }

    private Stored newRefund(String form) {
        long amount = 0;
        for (String field : form.split("&")) {
            if (field.startsWith("amount=")) {
                amount = Long.parseLong(field.substring("amount=".length()));
            }
        }
        refundedMinor.addAndGet(amount);
        int n = refunds.incrementAndGet();
        return new Stored(200, "{\"id\":\"re_fake_" + n + "\",\"object\":\"refund\",\"status\":\"succeeded\"}");
    }

    private Stored newCharge() {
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
