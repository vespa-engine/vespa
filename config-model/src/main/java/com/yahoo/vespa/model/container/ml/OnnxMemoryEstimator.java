// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.model.api.OnnxMemoryStats;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * Estimates the inference memory of an ONNX model in ONNX Runtime.
 *
 * @author glebashnik
 */
final class OnnxMemoryEstimator {

    private static final long MIN_MEMORY = 300L * 1024 * 1024;
    private static final long BASE_MEMORY = 100L * 1024 * 1024;

    private OnnxMemoryEstimator() {}

    /**
     * Returns the estimated inference memory of an ONNX model in ONNX Runtime, in bytes.
     * The estimate is 1.1 times the peak memory that {@code OnnxModelProbe} measured for the model, when it has measured it.
     * Otherwise, the estimate is 1.8 times the file size plus 100 MiB, and at least 300 MiB.
     * A file of unknown size gets the minimum estimate of 300 MiB.
     */
    static long estimate(OptionalLong fileSize, Optional<OnnxMemoryStats> memoryStats) {
        if (memoryStats.isPresent()) return (long) (1.1 * memoryStats.get().peakMemoryUsage());
        if (fileSize.isEmpty()) return MIN_MEMORY;

        return Math.max(MIN_MEMORY, (long) (1.8 * fileSize.getAsLong() + BASE_MEMORY));
    }

    /**
     * Returns whether the estimate is the default for a file of unknown size.
     * The estimate is the default when both the file size and the memory statistics are unknown.
     */
    static boolean usesDefaultEstimate(OptionalLong fileSize, Optional<OnnxMemoryStats> memoryStats) {
        return memoryStats.isEmpty() && fileSize.isEmpty();
    }

}
