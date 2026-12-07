// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.config.provision;

import org.junit.jupiter.api.Test;

import java.util.OptionalDouble;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author glebashnik
 */
public class SidecarSpecTest {

    private static SidecarSpec.Builder builder() {
        return SidecarSpec.builder()
                .id(0)
                .name("triton")
                .image(DockerImage.fromString("registry.example.com/repo/image:1.0"));
    }

    @Test
    void shm_size_defaults_to_the_container_runtime_default() {
        assertEquals(OptionalInt.empty(), builder().build().shmSizeMiB());
    }

    @Test
    void shm_size_is_kept_by_the_builder() {
        var spec = builder().shmSizeMiB(1024).build();
        assertEquals(OptionalInt.of(1024), spec.shmSizeMiB());
        assertEquals(spec, spec.toBuilder().build());
    }

    @Test
    void shm_size_must_be_positive() {
        assertThrows(IllegalArgumentException.class, () -> builder().shmSizeMiB(0).build());
    }

    @Test
    void memory_estimate_defaults_to_no_estimate() {
        assertEquals(OptionalDouble.empty(), builder().build().memoryEstimateGiB());
    }

    @Test
    void memory_estimate_is_kept_by_the_builder() {
        var spec = builder().memoryEstimateGiB(2.5).build();

        assertEquals(OptionalDouble.of(2.5), spec.memoryEstimateGiB());
        assertEquals(spec, spec.toBuilder().build());
    }

    @Test
    void memory_estimate_can_be_removed_by_the_builder() {
        var spec = builder().memoryEstimateGiB(2.5).build();

        var specWithoutEstimate = spec.toBuilder().memoryEstimateGiB(OptionalDouble.empty()).build();

        assertEquals(OptionalDouble.empty(), specWithoutEstimate.memoryEstimateGiB());
    }

    @Test
    void memory_estimate_may_be_zero() {
        assertEquals(OptionalDouble.of(0), builder().memoryEstimateGiB(0).build().memoryEstimateGiB());
    }

    @Test
    void memory_estimate_must_be_finite_and_non_negative() {
        assertThrows(IllegalArgumentException.class, () -> builder().memoryEstimateGiB(-1).build());
        assertThrows(IllegalArgumentException.class, () -> builder().memoryEstimateGiB(Double.NaN).build());
        assertThrows(IllegalArgumentException.class, () -> builder().memoryEstimateGiB(Double.POSITIVE_INFINITY).build());
    }

}
