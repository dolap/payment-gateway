package com.paymentgateway.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.testsupport.PostgresContainerSupport;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Deterministic proof of the race handling: the "winner" is held open mid-transaction with latches,
 * so we know for certain that the duplicate arrives while the winner is still in flight.
 */
@SpringBootTest
class IdempotencyServiceIT extends PostgresContainerSupport {

    record Body(String name) {}

    record Out(String value) {}

    @Autowired
    IdempotencyService idempotency;

    @Autowired
    JdbcTemplate jdbc;

    ExecutorService pool;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE idempotency_keys");
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    private IdempotentResponse<Out> run(String key, Supplier<IdempotentResponse<Out>> action) {
        return idempotency.execute(key, "POST", "/test", new Body("x"), Out.class, action);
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

    @Test
    void aDuplicateArrivingWhileTheWinnerIsInFlightWaitsThenReplaysWithoutRunningItsAction() throws Exception {
        var winnerStarted = new CountDownLatch(1);
        var releaseWinner = new CountDownLatch(1);
        var duplicateExecutions = new AtomicInteger();

        Future<IdempotentResponse<Out>> winner = pool.submit(() -> run("k", () -> {
            winnerStarted.countDown();
            await(releaseWinner); // transaction stays open, key claimed but uncommitted
            return IdempotentResponse.of(201, new Out("from-winner"));
        }));
        await(winnerStarted);

        Future<IdempotentResponse<Out>> duplicate = pool.submit(() -> run("k", () -> {
            duplicateExecutions.incrementAndGet();
            return IdempotentResponse.of(201, new Out("from-duplicate"));
        }));

        Thread.sleep(500);
        assertThat(duplicate.isDone())
                .as("the duplicate must be blocked on the winner's uncommitted claim, not answering early")
                .isFalse();

        releaseWinner.countDown();

        IdempotentResponse<Out> winnerResult = winner.get(10, TimeUnit.SECONDS);
        IdempotentResponse<Out> duplicateResult = duplicate.get(10, TimeUnit.SECONDS);

        assertThat(winnerResult.replayed()).isFalse();
        assertThat(duplicateResult.replayed()).isTrue();
        assertThat(duplicateResult.status()).isEqualTo(201);
        assertThat(duplicateResult.body()).isEqualTo(new Out("from-winner"));
        assertThat(duplicateExecutions).hasValue(0);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void ifTheWinnerFailsTheClaimIsReleasedAndTheWaitingDuplicateTakesOver() throws Exception {
        var winnerStarted = new CountDownLatch(1);
        var releaseWinner = new CountDownLatch(1);

        Future<IdempotentResponse<Out>> winner = pool.submit(() -> run("k", () -> {
            winnerStarted.countDown();
            await(releaseWinner);
            throw new IllegalStateException("boom");
        }));
        await(winnerStarted);

        Future<IdempotentResponse<Out>> duplicate =
                pool.submit(() -> run("k", () -> IdempotentResponse.of(201, new Out("from-duplicate"))));
        Thread.sleep(500);
        assertThat(duplicate.isDone()).isFalse();

        releaseWinner.countDown();

        assertThatThrownBy(() -> winner.get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class);
        IdempotentResponse<Out> result = duplicate.get(10, TimeUnit.SECONDS);
        assertThat(result.replayed()).isFalse();
        assertThat(result.body()).isEqualTo(new Out("from-duplicate"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void aFailedOperationLeavesNoClaimBehind() {
        assertThatThrownBy(() -> run("k", () -> {
                    throw new IllegalStateException("boom");
                }))
                .isInstanceOf(IllegalStateException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys", Integer.class))
                .isZero();
    }

    @Test
    void aDuplicateWithADifferentRequestIsRejectedEvenWhileWaiting() throws Exception {
        var winnerStarted = new CountDownLatch(1);
        var releaseWinner = new CountDownLatch(1);

        Future<IdempotentResponse<Out>> winner = pool.submit(() -> run("k", () -> {
            winnerStarted.countDown();
            await(releaseWinner);
            return IdempotentResponse.of(201, new Out("from-winner"));
        }));
        await(winnerStarted);

        Future<IdempotentResponse<Out>> different = pool.submit(() -> idempotency.execute(
                "k", "POST", "/test", new Body("a different body"), Out.class,
                () -> IdempotentResponse.of(201, new Out("must-not-run"))));
        Thread.sleep(300);
        releaseWinner.countDown();

        winner.get(10, TimeUnit.SECONDS);
        assertThatThrownBy(() -> different.get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IdempotencyKeyReuseException.class);
    }
}
