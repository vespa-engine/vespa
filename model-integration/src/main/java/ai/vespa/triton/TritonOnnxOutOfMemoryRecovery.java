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
 * Runs a request to an ONNX model again alone after Triton runs out of memory.
 * Requests that run at the same time share the memory, so a request can fail although it fits alone.
 * A request that also fails alone is probably too large.
 * "Alone" is not guaranteed, since Triton can continue to run an earlier request after the client timed out.
 * All models share the memory, so the evaluators of all models use the same instance of this class.
 *
 * @author glebashnik
 */
class TritonOnnxOutOfMemoryRecovery {

    private static final Logger log = Logger.getLogger(TritonOnnxOutOfMemoryRecovery.class.getName());

    // Limit how long one request delays all others.
    // The request first waits for the running requests, and then runs alone.
    private static final Duration MAX_WAIT_FOR_RUNNING_REQUESTS = Duration.ofSeconds(3);
    static final Duration MAX_TIME_TO_RUN_ALONE = Duration.ofSeconds(10);

    // Limits how long a request waits for another one that runs alone, or that waits to do so.
    private static final Duration MAX_WAIT_FOR_OTHER_RUN_ALONE = Duration.ofSeconds(1);

    /** Runs one request in Triton. */
    interface Evaluation {
        Map<String, Tensor> evaluate(Optional<Instant> deadline);
    }

    private final Duration maxWaitForRunningRequests;
    private final Duration maxWaitForOtherRunAlone;

    // Requests share the read lock. A request takes the write lock to run alone.
    // The lock is fair, so that new requests do not delay the request that waits to run alone.
    private final ReadWriteLock requestLock = new ReentrantReadWriteLock(true);

    // Lets one request at a time wait to run alone.
    // Several in a row would delay the other requests for too long.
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
     * Runs a request, and runs the request again alone if Triton runs out of memory.
     *
     * @throws OverloadException if Triton has too little memory for the requests that run at the same time,
     *                           also when the deadline passes while the request waits for other requests
     * @throws TritonException if the request fails, such as when it is too large
     * @throws TimeoutException if the deadline passes while the request runs, or if the request runs alone for too long
     */
    Map<String, Tensor> evaluate(Optional<Instant> deadline, Evaluation evaluation) {
        if (!tryLock(requestLock.readLock(), maxWaitForOtherRunAlone, deadline))
            throw new OverloadException("Triton ran out of memory, and is busy with a request that runs alone");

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
            throw new OverloadException("Triton ran out of memory, and another request is next to run alone", outOfMemory);

        try {
            return evaluateAlone(deadline, evaluation, outOfMemory);
        } finally {
            runAlonePermit.release();
        }
    }

    private Map<String, Tensor> evaluateAlone(Optional<Instant> deadline, Evaluation evaluation, TritonException outOfMemory) {
        if (!tryLock(requestLock.writeLock(), maxWaitForRunningRequests, deadline))
            throw new OverloadException("Triton ran out of memory, and is busy with other requests", outOfMemory);

        var maxDeadline = Instant.now().plus(MAX_TIME_TO_RUN_ALONE);
        boolean hasEarlierDeadline = deadline.filter(maxDeadline::isAfter).isPresent();

        try {
            return evaluation.evaluate(hasEarlierDeadline ? deadline : Optional.of(maxDeadline));
        } catch (TimeoutException e) {
            if (hasEarlierDeadline) throw e;
            throw new TimeoutException("Triton ran out of memory, and the request then ran alone for longer than the limit of " +
                                       MAX_TIME_TO_RUN_ALONE.toSeconds() + " seconds", e);
        } catch (TritonException e) {
            if (TritonOnnxClient.isOutOfMemory(e))
                log.warning("A request is probably too large, since it also fails when it runs alone: " + Exceptions.toMessageString(e));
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
            throw new TritonException("Interrupted while waiting to evaluate a model in Triton", e);
        }
    }

}
