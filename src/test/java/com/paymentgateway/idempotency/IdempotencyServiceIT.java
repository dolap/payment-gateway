package com.paymentgateway.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.testsupport.PostgresContainerSupport;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Deterministic tests of the three-phase protocol. Attempts are held mid-flight with latches, so every
 * scenario happens in a known order rather than depending on timing.
 */
// Background loops off: this context shares one database with the others in the JVM, and a live relay
// here would publish (and mark published) events that another test is asserting on.
@SpringBootTest(properties = {"gateway.outbox.relay.enabled=false", "gateway.webhooks.replay.enabled=false"})
class IdempotencyServiceIT extends PostgresContainerSupport {

    private static final String KEY = "key-1";

    record Body(String name) {}

    record Out(String value) {}

    /** Stands in for a process dying: an Error is not caught by the service's cleanup. */
    static class SimulatedCrash extends Error {}

    @Autowired
    IdempotencyService idempotency;

    @Autowired
    JdbcTemplate jdbc;

    ExecutorService pool;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE idempotency_keys");
        pool = Executors.newCachedThreadPool();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    /** Records what each phase did, and lets a test inject behaviour into phase 2. */
    static class Recorder implements IdempotentOperation<Out, String> {
        final UUID resource = UUID.randomUUID();
        final AtomicInteger prepares = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger completes = new AtomicInteger();
        final List<String> externalKeys = Collections.synchronizedList(new ArrayList<>());
        final List<UUID> resourcesInCall = Collections.synchronizedList(new ArrayList<>());
        volatile IntConsumer duringCall = n -> {};

        @Override
        public UUID prepare() {
            prepares.incrementAndGet();
            return resource;
        }

        @Override
        public String callExternal(UUID resourceId, String externalIdempotencyKey) {
            int n = calls.incrementAndGet();
            externalKeys.add(externalIdempotencyKey);
            resourcesInCall.add(resourceId);
            duringCall.accept(n);
            return "external-" + n;
        }

        @Override
        public IdempotentResponse<Out> complete(UUID resourceId, String externalResult) {
            completes.incrementAndGet();
            return IdempotentResponse.of(201, new Out(externalResult));
        }
    }

    private IdempotentResponse<Out> run(IdempotentOperation<Out, String> op) {
        return idempotency.execute(KEY, "POST", "/test", new Body("x"), Out.class, op);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void expireLease() {
        jdbc.update(
                "UPDATE idempotency_keys SET locked_until = clock_timestamp() - interval '1 second'"
                        + " WHERE idempotency_key = ?",
                KEY);
    }

    private String status() {
        return jdbc.queryForObject("SELECT status FROM idempotency_keys WHERE idempotency_key = ?", String.class, KEY);
    }

    private int attempt() {
        return jdbc.queryForObject("SELECT attempt FROM idempotency_keys WHERE idempotency_key = ?", Integer.class, KEY);
    }

    private boolean leaseIsHeld() {
        return jdbc.queryForObject(
                "SELECT locked_until > clock_timestamp() FROM idempotency_keys WHERE idempotency_key = ?",
                Boolean.class,
                KEY);
    }

    // ---------------- same key while another attempt is running ----------------

    @Test
    void aDuplicateWhileTheFirstAttemptIsInFlightGets409ThenReplaysOnceItCompletes() throws Exception {
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new Recorder();
        first.duringCall = n -> {
            inCall.countDown();
            await(release); // the provider call is "in flight": no transaction is open, the key is IN_PROGRESS
        };
        Future<IdempotentResponse<Out>> winner = pool.submit(() -> run(first));
        await(inCall);
        assertThat(status()).isEqualTo("IN_PROGRESS");

        var duplicate = new Recorder();
        assertThatThrownBy(() -> run(duplicate)).isInstanceOf(IdempotentRequestInProgressException.class);
        assertThat(duplicate.prepares).hasValue(0);
        assertThat(duplicate.calls).hasValue(0);

        release.countDown();
        IdempotentResponse<Out> result = winner.get(10, TimeUnit.SECONDS);
        assertThat(result.replayed()).isFalse();
        assertThat(status()).isEqualTo("COMPLETED");

        var afterwards = new Recorder();
        IdempotentResponse<Out> replay = run(afterwards);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.status()).isEqualTo(201);
        assertThat(replay.body()).isEqualTo(result.body());
        assertThat(afterwards.prepares).hasValue(0);
        assertThat(afterwards.calls).as("a replay never touches the provider").hasValue(0);
    }

    @Test
    void aDifferentRequestWithTheSameKeyIsRejectedWhileTheFirstIsInFlight() throws Exception {
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new Recorder();
        first.duringCall = n -> {
            inCall.countDown();
            await(release);
        };
        Future<IdempotentResponse<Out>> winner = pool.submit(() -> run(first));
        await(inCall);

        assertThatThrownBy(() -> idempotency.execute(
                        KEY, "POST", "/test", new Body("a different body"), Out.class, new Recorder()))
                .isInstanceOf(IdempotencyKeyReuseException.class);

        release.countDown();
        winner.get(10, TimeUnit.SECONDS);
    }

    // ---------------- failures that the process survives ----------------

    @Test
    void aFailedAttemptReleasesItsLeaseSoTheRetryProceedsImmediately() {
        var op = new Recorder();
        op.duringCall = n -> {
            if (n == 1) {
                throw new IllegalStateException("provider timed out");
            }
        };

        assertThatThrownBy(() -> run(op)).isInstanceOf(IllegalStateException.class);
        assertThat(status()).isEqualTo("IN_PROGRESS");
        assertThat(leaseIsHeld()).as("the lease is released, not left to expire").isFalse();

        IdempotentResponse<Out> result = run(op); // no waiting for expiry

        assertThat(result.replayed()).isFalse();
        assertThat(op.prepares).as("the local resource is created once, not per attempt").hasValue(1);
        assertThat(op.calls).hasValue(2);
        assertThat(op.completes).hasValue(1);
        assertThat(op.externalKeys).as("the provider sees the same key every time").containsExactly(KEY, KEY);
        assertThat(op.resourcesInCall).containsExactly(op.resource, op.resource);
        assertThat(attempt()).isEqualTo(2);
        assertThat(status()).isEqualTo("COMPLETED");
    }

    @Test
    void aFailureWhileApplyingTheResultRollsBackAndAllowsARetry() {
        var op = new Recorder() {
            @Override
            public IdempotentResponse<Out> complete(UUID resourceId, String externalResult) {
                if (completes.incrementAndGet() == 1) {
                    throw new IllegalStateException("database hiccup while saving");
                }
                return IdempotentResponse.of(201, new Out(externalResult));
            }
        };

        assertThatThrownBy(() -> run(op)).isInstanceOf(IllegalStateException.class);
        assertThat(status()).as("not marked completed: the completion transaction rolled back").isEqualTo("IN_PROGRESS");

        IdempotentResponse<Out> result = run(op);

        assertThat(result.replayed()).isFalse();
        assertThat(op.externalKeys).containsExactly(KEY, KEY); // the provider is asked again, with the same key
        assertThat(status()).isEqualTo("COMPLETED");
    }

    // ---------------- crash: nothing can clean up ----------------

    @Test
    void aCrashLeavesTheLeaseHeldThenAnExpiredLeaseIsRecoveredWithTheSameKeyAndResource() {
        var op = new Recorder();
        op.duringCall = n -> {
            if (n == 1) {
                throw new SimulatedCrash(); // dies after the provider call started, before anything is saved
            }
        };

        assertThatThrownBy(() -> run(op)).isInstanceOf(SimulatedCrash.class);
        assertThat(status()).isEqualTo("IN_PROGRESS");
        assertThat(leaseIsHeld()).as("a crash cannot release its lease").isTrue();

        // While the lease is valid a retry is told to wait.
        assertThatThrownBy(() -> run(op)).isInstanceOf(IdempotentRequestInProgressException.class);
        assertThat(op.calls).hasValue(1);

        expireLease();
        IdempotentResponse<Out> result = run(op);

        assertThat(result.replayed()).isFalse();
        assertThat(op.prepares).as("the payment is resumed, not created again").hasValue(1);
        assertThat(op.calls).hasValue(2);
        assertThat(op.completes).hasValue(1);
        assertThat(op.externalKeys).as("same key: this is what lets the provider deduplicate").containsExactly(KEY, KEY);
        assertThat(op.resourcesInCall).containsExactly(op.resource, op.resource);
        assertThat(attempt()).isEqualTo(2);
        assertThat(status()).isEqualTo("COMPLETED");

        assertThat(run(new Recorder()).replayed()).isTrue();
    }

    // ---------------- fencing ----------------

    @Test
    void aStalledAttemptCannotCompleteAfterANewerAttemptTookOver() throws Exception {
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stalled = new Recorder();
        stalled.duringCall = n -> {
            inCall.countDown();
            await(release); // alive but slow: it outlives its lease
        };
        Future<IdempotentResponse<Out>> stalledResult = pool.submit(() -> run(stalled));
        await(inCall);

        expireLease();
        var newer = new Recorder();
        IdempotentResponse<Out> newerResult = run(newer); // takes over and completes
        assertThat(newerResult.replayed()).isFalse();
        assertThat(newer.prepares).hasValue(0);
        assertThat(newer.resourcesInCall).as("the newer attempt resumes the stalled one's resource").containsExactly(stalled.resource);
        assertThat(attempt()).isEqualTo(2);

        release.countDown(); // the stalled attempt wakes up and tries to finish

        assertThatThrownBy(() -> stalledResult.get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IdempotentRequestInProgressException.class);
        assertThat(stalled.completes).as("its result was never applied").hasValue(0);
        assertThat(newer.completes).hasValue(1);
        assertThat(status()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject(
                        "SELECT response_body FROM idempotency_keys WHERE idempotency_key = ?", String.class, KEY))
                .isEqualTo("{\"value\":\"external-1\"}"); // the newer attempt's response, untouched
    }

    @Test
    void aStalledAttemptCannotCompleteWhileTheNewerAttemptIsStillRunning() throws Exception {
        // Here the key is still IN_PROGRESS when the stale attempt wakes up, so only the attempt number
        // (the fencing token) can stop it. A status check alone would let it through.
        var stalledInCall = new CountDownLatch(1);
        var releaseStalled = new CountDownLatch(1);
        var stalled = new Recorder();
        stalled.duringCall = n -> {
            stalledInCall.countDown();
            await(releaseStalled);
        };
        Future<IdempotentResponse<Out>> stalledResult = pool.submit(() -> run(stalled));
        await(stalledInCall);

        expireLease();
        var newerInCall = new CountDownLatch(1);
        var releaseNewer = new CountDownLatch(1);
        var newer = new Recorder();
        newer.duringCall = n -> {
            newerInCall.countDown();
            await(releaseNewer);
        };
        Future<IdempotentResponse<Out>> newerResult = pool.submit(() -> run(newer));
        await(newerInCall); // the newer attempt now owns the key and is mid-call
        assertThat(attempt()).isEqualTo(2);

        releaseStalled.countDown(); // the stale attempt tries to finish while attempt 2 is still running

        assertThatThrownBy(() -> stalledResult.get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IdempotentRequestInProgressException.class);
        assertThat(stalled.completes).as("the stale attempt applied nothing").hasValue(0);
        assertThat(status()).as("and it did not steal or finish the key").isEqualTo("IN_PROGRESS");
        assertThat(leaseIsHeld()).as("nor did its cleanup release the newer attempt's lease").isTrue();

        releaseNewer.countDown();
        assertThat(newerResult.get(10, TimeUnit.SECONDS).replayed()).isFalse();
        assertThat(newer.completes).hasValue(1);
        assertThat(status()).isEqualTo("COMPLETED");
    }

    @Test
    void onlyOneOfSeveralConcurrentRecoveriesTakesOver() throws Exception {
        var crashed = new Recorder();
        crashed.duringCall = n -> {
            throw new SimulatedCrash();
        };
        assertThatThrownBy(() -> run(crashed)).isInstanceOf(SimulatedCrash.class);
        expireLease();

        int contenders = 6;
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        List<Recorder> ops = new ArrayList<>();
        List<Future<IdempotentResponse<Out>>> futures = new ArrayList<>();
        for (int i = 0; i < contenders; i++) {
            var op = new Recorder();
            op.duringCall = n -> {
                inCall.countDown();
                await(release);
            };
            ops.add(op);
            futures.add(pool.submit(() -> {
                await(go);
                return run(op);
            }));
        }
        go.countDown();

        await(inCall); // one contender won the takeover and is now in phase 2
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (futures.stream().filter(Future::isDone).count() < contenders - 1 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        release.countDown();

        int succeeded = 0;
        int told409 = 0;
        for (var future : futures) {
            try {
                future.get(10, TimeUnit.SECONDS);
                succeeded++;
            } catch (ExecutionException e) {
                assertThat(e).hasCauseInstanceOf(IdempotentRequestInProgressException.class);
                told409++;
            }
        }
        assertThat(succeeded).isEqualTo(1);
        assertThat(told409).isEqualTo(contenders - 1);
        assertThat(ops.stream().mapToInt(o -> o.calls.get()).sum())
                .as("exactly one recovery reached the provider").isEqualTo(1);
        assertThat(attempt()).isEqualTo(2);
    }

    // ---------------- operations with no external call ----------------

    @Test
    void aLocalOperationRunsOnceAndIsReplayedAfterwards() {
        var runs = new AtomicInteger();

        var first = idempotency.execute(
                KEY, "POST", "/local", null, Out.class, () -> IdempotentResponse.of(200, new Out("done-" + runs.incrementAndGet())));
        var second = idempotency.execute(
                KEY, "POST", "/local", null, Out.class, () -> IdempotentResponse.of(200, new Out("done-" + runs.incrementAndGet())));

        assertThat(first.replayed()).isFalse();
        assertThat(second.replayed()).isTrue();
        assertThat(second.body()).isEqualTo(new Out("done-1"));
        assertThat(runs).hasValue(1);
    }

    @Test
    void aFailingLocalOperationReleasesTheKeySoARetryRunsItAgain() {
        var runs = new AtomicInteger();

        assertThatThrownBy(() -> idempotency.execute(KEY, "POST", "/local", null, Out.class, () -> {
                    runs.incrementAndGet();
                    throw new IllegalStateException("business rule violated");
                }))
                .isInstanceOf(IllegalStateException.class);
        var retry = idempotency.execute(
                KEY, "POST", "/local", null, Out.class, () -> IdempotentResponse.of(200, new Out("ok")));

        assertThat(retry.replayed()).isFalse();
        assertThat(runs).hasValue(1);
        assertThat(status()).isEqualTo("COMPLETED");
    }
}
