// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.model.api.OnnxMemoryStats;
import com.yahoo.config.model.api.OnnxModelOptions;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * The spec of an ONNX model, which ONNX Runtime loads in the container or in Triton's ONNX Runtime backend, as the cluster decides.
 *
 * @author glebashnik
 */
public record OnnxModelSpec(MlModelFile file, OnnxModelOptions options) implements MlModelSpec {

    private static final long MIN_MEMORY = 300L * 1024 * 1024;
    private static final long BASE_MEMORY = 100L * 1024 * 1024;
    private static final long DEFAULT_MEMORY = 500L * 1024 * 1024;

    public OnnxModelSpec {
        Objects.requireNonNull(file);
        Objects.requireNonNull(options);
    }

    public static OnnxModelSpec of(ApplicationFile file, OnnxModelOptions options) {
        return new OnnxModelSpec(MlModelFile.of(file), options);
    }

    @Override
    public String redactedId() { return file.redactedId(); }

    @Override
    public List<MlModelFile> files() { return List.of(file); }

    @Override
    public List<MlModelFile> loadedFiles(ApplicationContainerCluster cluster) { return files(); }

    // ONNX Runtime in the container shares a session per model content and options, see {@code EmbeddedOnnxRuntime}.
    // Triton's ONNX Runtime backend loads one model per model content and options, see {@code TritonOnnxRuntime}.
    // When Triton pools the output of an embedder, it also loads one model per pooling, which the identity leaves out,
    // so embedders of one model with different pooling count as one copy.
    @Override
    public boolean isSharedBetweenComponents(ApplicationContainerCluster cluster) { return true; }

    @Override
    public Record identity(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        return new Identity(properties.apply(file).identity(), options);
    }

    @Override
    public long estimatedInferenceMemoryInBytes(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        var fileProperties = properties.apply(file);
        long inferenceMemory = estimatedInferenceMemoryInBytes(fileProperties.sizeInBytes(), fileProperties.memoryStats());
        return cluster.usesTritonForOnnx() ? (long) (inferenceMemory * cluster.tritonOnnxModelCostFactor()) : inferenceMemory;
    }

    @Override
    public List<MlModelFile> filesOfUnknownSize(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        var fileProperties = properties.apply(file);
        return usesDefaultEstimate(fileProperties.sizeInBytes(), fileProperties.memoryStats()) ? List.of(file) : List.of();
    }

    /**
     * Returns the estimated inference memory of an ONNX model in ONNX Runtime, in bytes.
     * The estimate is 1.1 times the peak memory that {@code OnnxModelProbe} measured for the model, when it has measured it.
     * Otherwise, the estimate is 1.8 times the file size plus 100 MiB, and at least 300 MiB.
     * A file of unknown size is estimated at 500 MiB.
     */
    static long estimatedInferenceMemoryInBytes(OptionalLong fileSize, Optional<OnnxMemoryStats> memoryStats) {
        if (memoryStats.isPresent()) return (long) (1.1 * memoryStats.get().peakMemoryUsage());
        if (fileSize.isEmpty()) return DEFAULT_MEMORY;

        return Math.max(MIN_MEMORY, (long) (1.8 * fileSize.getAsLong() + BASE_MEMORY));
    }

    /** Returns whether the estimate is the default for a file of unknown size, since the size of the file is unknown and there are no memory statistics. */
    static boolean usesDefaultEstimate(OptionalLong fileSize, Optional<OnnxMemoryStats> memoryStats) {
        return memoryStats.isEmpty() && fileSize.isEmpty();
    }

    private record Identity(String fileIdentity, OnnxModelOptions options) {}

}
