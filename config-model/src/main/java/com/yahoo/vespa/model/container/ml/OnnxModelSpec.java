// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.model.api.OnnxModelOptions;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * The spec of an ONNX model, which ONNX Runtime loads in the container or in Triton's ONNX Runtime backend, as the cluster decides.
 *
 * @author glebashnik
 */
public record OnnxModelSpec(MlModelFile file, OnnxModelOptions options) implements MlModelSpec {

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
        long inferenceMemory = OnnxMemoryEstimator.estimate(fileProperties.sizeInBytes(), fileProperties.memoryStats());
        return cluster.usesTritonForOnnx() ? (long) (inferenceMemory * cluster.tritonOnnxModelCostFactor()) : inferenceMemory;
    }

    @Override
    public List<MlModelFile> filesOfUnknownSize(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        var fileProperties = properties.apply(file);
        return OnnxMemoryEstimator.usesDefaultEstimate(fileProperties.sizeInBytes(), fileProperties.memoryStats()) ? List.of(file) : List.of();
    }

    // The estimate of an ONNX model needs no metadata of the model file.
    @Override
    public List<MlModelFile> filesOfUnknownMetadata() { return List.of(); }

    private record Identity(String fileIdentity, OnnxModelOptions options) {}

}
