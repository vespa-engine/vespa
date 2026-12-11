// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.model.api.OnnxMemoryStats;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author glebashnik
 */
class OnnxModelSpecTest {

    private static final long MIB = 1024L * 1024;

    @Test
    void estimate_grows_with_the_file_size() {
        assertEquals(1000 * MIB, OnnxModelSpec.estimatedInferenceMemoryInBytes(OptionalLong.of(500 * MIB), Optional.empty()));
    }

    @Test
    void estimate_of_a_small_file_is_300_mib() {
        assertEquals(300 * MIB, OnnxModelSpec.estimatedInferenceMemoryInBytes(OptionalLong.of(MIB), Optional.empty()));
    }

    @Test
    void file_of_unknown_size_is_estimated_as_a_file_of_1_gib() {
        long estimateOf1Gib = OnnxModelSpec.estimatedInferenceMemoryInBytes(OptionalLong.of(1024 * MIB), Optional.empty());

        assertEquals(estimateOf1Gib, OnnxModelSpec.estimatedInferenceMemoryInBytes(OptionalLong.empty(), Optional.empty()));
        assertTrue(OnnxModelSpec.usesDefaultFileSize(OptionalLong.empty(), Optional.empty()));
    }

    @Test
    void estimate_with_memory_stats_is_its_peak_memory_and_a_margin() {
        var stats = Optional.of(new OnnxMemoryStats(1000, 2000, 500, 100));

        assertEquals(2200, OnnxModelSpec.estimatedInferenceMemoryInBytes(OptionalLong.empty(), stats));
        assertFalse(OnnxModelSpec.usesDefaultFileSize(OptionalLong.empty(), stats));
    }

}
