// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.triton;

import com.yahoo.language.process.OverloadException;
import com.yahoo.language.process.TimeoutException;
import com.yahoo.tensor.Tensor;
import com.yahoo.yolean.Exceptions;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.logging.Logger;

/**
 * Handles out-of-memory errors from Triton during ONNX model inference.
 *
 * Triton runs several inference requests at the same time.
 * These inference requests share the memory of the GPU or CPU they run on.
 * An inference request can therefore run out of memory because of the others, although it fits when it runs alone.
 *
 * This class runs such an inference request a second time, alone.
 * It holds back new inference requests, waits for the running ones to finish, and then runs the failed one.
 * An inference request that does not get its turn in time fails with an {@link OverloadException}, since it can succeed later.
 * An inference request that runs out of memory again fails with a {@link TritonException}, since it might be too large.
 *
 * An instance holds back only the inference requests that go through it.
 * The evaluators of all ONNX models in Triton therefore use the same instance.
 *
 * @author glebashnik
 */
class TritonOnnxOutOfMemoryRecovery {

    private static final Logger log = Logger.getLogger(TritonOnnxOutOfMemoryRecovery.class.getName());

    // Limit how long one inference request delays all others.
    // The inference request first waits for the running ones, and then runs alone.
    private static final Duration MAX_WAIT_FOR_RUNNING_REQUESTS = Duration.ofSeconds(3);
    static final Duration MAX_TIME_TO_RUN_ALONE = Duration.ofSeconds(10);

    // Limits how long an inference request waits for another one that runs alone, or that waits to do so.
    private static final Duration MAX_WAIT_FOR_OTHER_RUN_ALONE = Duration.ofSeconds(1);

    // The messages reach users who may not know Triton, so they do not name Triton.
    private static final String NOT_ENOUGH_MEMORY = "Not enough memory for concurrent ONNX model inference. ";

    /** Runs one inference request in Triton. */
    interface Evaluation {
        Map<String, Tensor> evaluate(Optional<Instant> deadline);
    }

    private final Duration maxWaitForRunningRequests;
    private final Duration maxWaitForOtherRunAlone;

    // Inference requests share the read lock. An inference request takes the write lock to run alone.
    // The lock is fair, so that new inference requests do not delay the one that waits to run alone.
    private final ReadWriteLock requestLock = new ReentrantReadWriteLock(true);

    // Lets one inference request at a time wait to run alone.
    // Several in a row would delay the others for too long.
    private final Semaphore runAlonePermit = new Semaphore(1);

    TritonOnnxOutOfMemoryRecovery() {
        this(MAX_WAIT_FOR_RUNNING_REQUESTS, MAX_WAIT_FOR_OTHER_RUN_ALONE);
    }

    // For tests.
    TritonOnnxOutOfMemoryRecovery(Duration maxWaitForRunningRequests, Duration maxWaitForOtherRunAlone) {
        this.maxWaitForRunningRequests = maxWaitForRunningRequests;
        this.maxWaitForOtherRunAlone = maxWaitForOtherRunAlone;
    }

    /**
     * Runs an inference request, and runs it again alone if Triton runs out of memory.
     *
     * @throws OverloadException if Triton has too little memory for the inference requests that run at the same time,
     *                           also when the deadline passes while the inference request waits for others
     * @throws TritonException if the inference request fails, such as when it is too large
     * @throws TimeoutException if the deadline passes while the inference request runs, or if it runs alone for too long
     */
    Map<String, Tensor> evaluate(Optional<Instant> deadline, Evaluation evaluation) {
        if (!tryLock(requestLock.readLock(), maxWaitForOtherRunAlone, deadline))
            throw new OverloadException(NOT_ENOUGH_MEMORY + "The inference request did not start, since an earlier one is retried first");

        TritonException outOfMemory;
        try {
            return evaluation.evaluate(deadline);
        } catch (TritonException e) {
            if (!TritonOnnxClient.isOutOfMemory(e)) throw e;
            outOfMemory = e;
        } finally {
            requestLock.readLock().unlock();
        }

        if (!runAlonePermit.tryAcquire())
            throw new OverloadException(NOT_ENOUGH_MEMORY + "The inference request was not retried, since another one already waits for a retry",
                                        outOfMemory);

        try {
            return evaluateAlone(deadline, evaluation, outOfMemory);
        } finally {
            runAlonePermit.release();
        }
    }

    private Map<String, Tensor> evaluateAlone(Optional<Instant> deadline, Evaluation evaluation, TritonException outOfMemory) {
        if (!tryLock(requestLock.writeLock(), maxWaitForRunningRequests, deadline))
            throw new OverloadException(NOT_ENOUGH_MEMORY + "The inference request was not retried, since others did not finish in time",
                                        outOfMemory);

        var maxDeadline = Instant.now().plus(MAX_TIME_TO_RUN_ALONE);
        boolean hasEarlierDeadline = deadline.filter(maxDeadline::isAfter).isPresent();

        try {
            return evaluation.evaluate(hasEarlierDeadline ? deadline : Optional.of(maxDeadline));
        } catch (TimeoutException e) {
            if (hasEarlierDeadline) throw e;
            throw new TimeoutException(NOT_ENOUGH_MEMORY +
                                       "A retry with no other inference requests running took longer than the limit of " +
                                       MAX_TIME_TO_RUN_ALONE.toSeconds() + " seconds", e);
        } catch (TritonException e) {
            if (TritonOnnxClient.isOutOfMemory(e))
                // "likely without other requests running" - Triton can still run earlier inference request that timed out in the client.
                log.warning("This inference request ran out of memory, likely without other requests running, so it might be too large: " +
                            Exceptions.toMessageString(e));
            throw e;
        } finally {
            requestLock.writeLock().unlock();
        }
    }

    private static boolean tryLock(Lock lock, Duration maxWait, Optional<Instant> deadline) {
        var wait = deadline.map(instant -> Duration.between(Instant.now(), instant))
                           .filter(timeToDeadline -> timeToDeadline.compareTo(maxWait) < 0)
                           .orElse(maxWait);
        try {
            // Unlike tryLock(), a tryLock with a timeout respects the fairness of the lock.
            return lock.tryLock(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TritonException("Interrupted while waiting for ONNX model inference", e);
        }
    }

}
