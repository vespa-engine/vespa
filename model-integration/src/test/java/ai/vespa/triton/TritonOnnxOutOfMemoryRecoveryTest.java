// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.triton;

import com.yahoo.language.process.OverloadException;
import com.yahoo.tensor.Tensor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests which inference requests {@link TritonOnnxOutOfMemoryRecovery} runs again alone, with a simulated Triton.
 *
 * @author glebashnik
 */
@Timeout(20) // Shorter than LONG, so that an inference request that waits for too long fails its test
class TritonOnnxOutOfMemoryRecoveryTest {

    private static final Map<String, Tensor> OUTPUTS = Map.of("y", Tensor.from("tensor<float>(d0[1]):[2]"));
    private static final Optional<Instant> NO_DEADLINE = Optional.empty();
    private static final Duration SHORT = Duration.ofMillis(50);
    private static final Duration LONG = Duration.ofMinutes(1);

    // The inference requests that run at the same time in the simulated Triton share this memory.
    private static final int MEMORY = 100;

    private final AtomicInteger usedMemory = new AtomicInteger();
    private final AtomicInteger evaluations = new AtomicInteger();

    private final ExecutorService executor = Executors.newCachedThreadPool();

    @AfterEach
    void shutDown() {
        executor.shutdownNow();
    }

    @Test
    void request_that_fits_runs_once() {
        var recovery = new TritonOnnxOutOfMemoryRecovery();

        assertEquals(OUTPUTS, evaluate(recovery, MEMORY));

        assertEquals(1, evaluations.get());
    }

    @Test
    void request_that_is_too_large_fails_after_it_has_run_alone() {
        var recovery = new TritonOnnxOutOfMemoryRecovery();

        var exception = assertThrows(TritonException.class, () -> evaluate(recovery, MEMORY + 1));

        assertTrue(TritonOnnxClient.isOutOfMemory(exception));
        assertEquals(2, evaluations.get());
        assertEquals(OUTPUTS, evaluate(recovery, MEMORY));
    }

    @Test
    void request_that_fails_with_another_error_does_not_run_again() {
        var recovery = new TritonOnnxOutOfMemoryRecovery();
        var failure = new TritonException("Unknown model", new RuntimeException("NOT_FOUND"));

        var exception = assertThrows(TritonException.class, () -> recovery.evaluate(NO_DEADLINE, deadline -> {
            evaluations.incrementAndGet();
            throw failure;
        }));

        assertEquals(failure, exception);
        assertEquals(1, evaluations.get());
        assertEquals(OUTPUTS, evaluate(recovery, MEMORY));
    }

    @Test
    void request_that_fits_alone_waits_for_the_running_request_and_new_requests_wait_for_both() throws Exception {
        var recovery = new TritonOnnxOutOfMemoryRecovery(LONG, LONG);
        var first = new BlockedRequest(recovery, 60);
        var second = submit(recovery, 60);
        awaitEvaluations(2);

        var third = submit(recovery, 10);
        assertStillWaiting(second);
        assertStillWaiting(third);
        assertEquals(2, evaluations.get(), "The third inference request does not start before the second has run alone");

        first.finish();
        assertEquals(OUTPUTS, second.get());
        assertEquals(OUTPUTS, third.get());
        assertEquals(4, evaluations.get());
    }

    @Test
    void only_one_request_waits_to_run_alone() throws Exception {
        var recovery = new TritonOnnxOutOfMemoryRecovery(LONG, LONG);
        var first = new BlockedRequest(recovery, 60);

        // Both inference requests have started before one of them waits to run alone.
        var started = new CountDownLatch(2);
        var others = new ArrayList<Future<Map<String, Tensor>>>();
        for (int i = 0; i < 2; i++) {
            others.add(executor.submit(() -> recovery.evaluate(NO_DEADLINE, deadline -> {
                started.countDown();
                await(started);
                return simulateTriton(60);
            })));
        }
        while (others.stream().noneMatch(Future::isDone)) Thread.sleep(1);
        first.finish();

        var results = new ArrayList<Object>();
        for (var other : others) {
            try {
                results.add(other.get());
            } catch (ExecutionException e) {
                results.add(e.getCause().getClass());
            }
        }
        assertTrue(results.containsAll(List.of(OUTPUTS, OverloadException.class)), results.toString());
    }

    @Test
    void request_is_rejected_when_the_running_requests_take_too_long() throws Exception {
        var recovery = new TritonOnnxOutOfMemoryRecovery(SHORT, LONG);
        var first = new BlockedRequest(recovery, 60);

        assertThrows(OverloadException.class, () -> evaluate(recovery, 60));

        assertEquals(OUTPUTS, evaluate(recovery, 40), "Other inference requests run again");
        first.finish();
        assertEquals(OUTPUTS, evaluate(recovery, MEMORY));
    }

    @Test
    void request_does_not_wait_to_run_alone_after_its_deadline() throws Exception {
        var recovery = new TritonOnnxOutOfMemoryRecovery(LONG, LONG);
        var first = new BlockedRequest(recovery, 60);

        var deadline = Optional.of(Instant.now().plus(SHORT));
        assertThrows(OverloadException.class, () -> recovery.evaluate(deadline, d -> simulateTriton(60)));

        first.finish();
    }

    @Test
    void new_request_is_rejected_when_another_request_runs_alone_for_too_long() throws Exception {
        var recovery = new TritonOnnxOutOfMemoryRecovery(LONG, SHORT);
        var isRunningAlone = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var alone = executor.submit(() -> recovery.evaluate(NO_DEADLINE, deadline -> {
            if (evaluations.incrementAndGet() == 1) throw outOfMemory();
            isRunningAlone.countDown();
            await(finish);
            return OUTPUTS;
        }));
        await(isRunningAlone);

        assertThrows(OverloadException.class, () -> evaluate(recovery, 10));

        finish.countDown();
        assertEquals(OUTPUTS, alone.get());
        assertEquals(OUTPUTS, evaluate(recovery, 10));
    }

    @Test
    void time_to_run_alone_is_limited_also_when_the_deadline_is_later() {
        var recovery = new TritonOnnxOutOfMemoryRecovery();
        var early = Optional.of(Instant.now().plus(TritonOnnxOutOfMemoryRecovery.MAX_TIME_TO_RUN_ALONE.dividedBy(2)));
        var late = Optional.of(Instant.now().plus(TritonOnnxOutOfMemoryRecovery.MAX_TIME_TO_RUN_ALONE.multipliedBy(2)));

        assertEquals(early, deadlineToRunAlone(recovery, early));
        for (var deadline : List.of(late, NO_DEADLINE)) {
            var latest = Instant.now().plus(TritonOnnxOutOfMemoryRecovery.MAX_TIME_TO_RUN_ALONE).plusSeconds(1);
            assertTrue(deadlineToRunAlone(recovery, deadline).orElseThrow().isBefore(latest));
        }
    }

    @Test
    void timeout_of_a_request_that_runs_alone_names_the_limit_when_the_deadline_is_later() {
        var recovery = new TritonOnnxOutOfMemoryRecovery();
        var limit = TritonOnnxOutOfMemoryRecovery.MAX_TIME_TO_RUN_ALONE;
        var timeout = new com.yahoo.language.process.TimeoutException("Deadline exceeded");

        assertEquals(timeout, timeoutWhenRunningAlone(recovery, Optional.of(Instant.now().plus(limit.dividedBy(2))), timeout));

        for (var deadline : List.of(Optional.of(Instant.now().plus(limit.multipliedBy(2))), NO_DEADLINE)) {
            var exception = timeoutWhenRunningAlone(recovery, deadline, timeout);
            assertTrue(exception.getMessage().contains("limit of 10 seconds"), exception.getMessage());
            assertEquals(timeout, exception.getCause());
        }
    }

    @Test
    void every_request_under_load_succeeds_or_is_rejected_with_the_right_error() throws Exception {
        var recovery = new TritonOnnxOutOfMemoryRecovery();
        var sizes = List.of(10, 30, 60, 90, MEMORY + 1);

        var requests = new ArrayList<Future<Map<String, Tensor>>>();
        for (int i = 0; i < 500; i++) requests.add(submit(recovery, sizes.get(i % sizes.size())));

        int succeeded = 0;
        for (int i = 0; i < requests.size(); i++) {
            var isTooLarge = sizes.get(i % sizes.size()) > MEMORY;
            try {
                assertEquals(OUTPUTS, requests.get(i).get());
                assertFalse(isTooLarge);
                succeeded++;
            } catch (ExecutionException e) {
                if (!isTooLarge) assertInstanceOf(OverloadException.class, e.getCause());
            }
        }
        assertTrue(succeeded > 0);
        assertEquals(OUTPUTS, evaluate(recovery, MEMORY));
    }

    private Optional<Instant> deadlineToRunAlone(TritonOnnxOutOfMemoryRecovery recovery, Optional<Instant> deadline) {
        var deadlines = new ArrayList<Optional<Instant>>();
        assertThrows(TritonException.class, () -> recovery.evaluate(deadline, d -> {
            deadlines.add(d);
            throw outOfMemory();
        }));

        assertEquals(2, deadlines.size());
        assertEquals(deadline, deadlines.get(0));
        return deadlines.get(1);
    }

    private static RuntimeException timeoutWhenRunningAlone(TritonOnnxOutOfMemoryRecovery recovery, Optional<Instant> deadline,
                                                            RuntimeException timeout) {
        var attempts = new AtomicInteger();
        return assertThrows(com.yahoo.language.process.TimeoutException.class, () -> recovery.evaluate(deadline, d -> {
            throw attempts.incrementAndGet() == 1 ? outOfMemory() : timeout;
        }));
    }

    /** An inference request that is running in Triton until {@link #finish} is called. */
    private class BlockedRequest {

        private final CountDownLatch finish = new CountDownLatch(1);
        private final Future<Map<String, Tensor>> result;

        BlockedRequest(TritonOnnxOutOfMemoryRecovery recovery, int memory) throws InterruptedException {
            var isRunning = new CountDownLatch(1);
            result = executor.submit(() -> recovery.evaluate(NO_DEADLINE, deadline -> {
                usedMemory.addAndGet(memory);
                evaluations.incrementAndGet();
                isRunning.countDown();
                await(finish);
                usedMemory.addAndGet(-memory);
                return OUTPUTS;
            }));
            isRunning.await();
        }

        void finish() throws Exception {
            finish.countDown();
            assertEquals(OUTPUTS, result.get());
        }

    }

    private Future<Map<String, Tensor>> submit(TritonOnnxOutOfMemoryRecovery recovery, int memory) {
        return executor.submit(() -> evaluate(recovery, memory));
    }

    private Map<String, Tensor> evaluate(TritonOnnxOutOfMemoryRecovery recovery, int memory) {
        return recovery.evaluate(NO_DEADLINE, deadline -> simulateTriton(memory));
    }

    private Map<String, Tensor> simulateTriton(int memory) {
        evaluations.incrementAndGet();
        try {
            if (usedMemory.addAndGet(memory) > MEMORY) throw outOfMemory();
            Thread.sleep(1);
            return OUTPUTS;
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        } finally {
            usedMemory.addAndGet(-memory);
        }
    }

    private static TritonException outOfMemory() {
        return new TritonException("Failed to evaluate model",
                                   new RuntimeException("Failed to allocate memory for requested buffer of size 1073741824"));
    }

    private void awaitEvaluations(int count) throws InterruptedException {
        while (evaluations.get() < count) Thread.sleep(1);
    }

    private static void assertStillWaiting(Future<?> request) {
        assertThrows(TimeoutException.class, () -> request.get(SHORT.toMillis(), TimeUnit.MILLISECONDS));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

}
