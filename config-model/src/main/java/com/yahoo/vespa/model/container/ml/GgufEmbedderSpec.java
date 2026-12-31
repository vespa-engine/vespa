// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The spec of a GGUF model of a {@code GgufEmbedder}, with its multimodal projector, if any.
 * llama.cpp loads it in the container or in Triton's llama.cpp backend, as the cluster decides.
 *
 * @param metadata the GGUF metadata of {@code file}, or empty if it is unknown
 * @author glebashnik
 */
public record GgufEmbedderSpec(MlModelFile file, Optional<MlModelFile> projectorFile, GgufEmbedderConfig config,
                               Optional<GgufMetadata> metadata) implements MlModelSpec {

    public GgufEmbedderSpec {
        Objects.requireNonNull(file);
        Objects.requireNonNull(projectorFile);
        Objects.requireNonNull(config);
        Objects.requireNonNull(metadata);
    }

    @Override
    public String redactedId() { return file.redactedId(); }

    @Override
    public List<MlModelFile> files() {
        return Stream.concat(Stream.of(file), projectorFile.stream()).toList();
    }

    // Only Triton's llama.cpp backend loads the multimodal projector.
    @Override
    public List<MlModelFile> loadedFiles(ApplicationContainerCluster cluster) {
        return cluster.usesTritonForLlamacpp() ? files() : List.of(file);
    }

    // Triton's llama.cpp backend loads one model per content of the model and the projector, and options, see {@code TritonLlamacppRuntime}.
    // llama.cpp in the container loads a copy for each component, see {@code EmbeddedLlamacppRuntime}.
    @Override
    public boolean isSharedBetweenComponents(ApplicationContainerCluster cluster) { return cluster.usesTritonForLlamacpp(); }

    @Override
    public Record identity(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        var fileIdentities = loadedFiles(cluster).stream().map(loadedFile -> properties.apply(loadedFile).identity()).toList();
        return new Identity(fileIdentities, config.parallel(), config.contextSize(), config.logicalMaxBatchSize(), config.physicalMaxBatchSize(),
                            config.gpuLayers(), config.poolingType(), config.seed(), config.threads(), config.batchThreads(),
                            config.imageMinTokens(), config.imageMaxTokens());
    }

    // Estimates the projector by its weights only, since it has no KV cache.
    // The estimate leaves out the compute buffer of its image encoder.
    @Override
    public long estimatedInferenceMemoryInBytes(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        var fileSize = properties.apply(file).sizeInBytes();
        if ( ! cluster.usesTritonForLlamacpp())
            return LlamacppMemoryEstimator.estimateEmbedderInJllama(fileSize, metadata, config.contextSize(), config.parallel(),
                                                                    config.logicalMaxBatchSize(), config.physicalMaxBatchSize());

        long projectorMemory = projectorFile.map(projector -> LlamacppMemoryEstimator.estimateWeights(properties.apply(projector).sizeInBytes()))
                                            .orElse(0L);
        boolean tokenEmbeddings = config.poolingType() == GgufEmbedderConfig.PoolingType.Enum.NONE;
        return LlamacppMemoryEstimator.estimateEmbedderInTriton(fileSize, metadata, config.contextSize(), config.parallel(),
                                                                config.logicalMaxBatchSize(), config.physicalMaxBatchSize(),
                                                                tokenEmbeddings) + projectorMemory;
    }

    @Override
    public List<MlModelFile> filesOfUnknownSize(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        return loadedFiles(cluster).stream()
                                   .filter(loadedFile -> properties.apply(loadedFile).sizeInBytes().isEmpty())
                                   .toList();
    }

    @Override
    public List<MlModelFile> filesOfUnknownMetadata() {
        return metadata.isEmpty() ? List.of(file) : List.of();
    }

    // Holds the options which {@code TritonLlamacppRuntime} hashes into the name of the model in Triton.
    // Embedders with configs which differ only in other options, such as {@code normalize}, share a model in Triton.
    private record Identity(List<String> fileIdentities, int parallel, int contextSize, int logicalMaxBatchSize, int physicalMaxBatchSize,
                            int gpuLayers, GgufEmbedderConfig.PoolingType.Enum poolingType, int seed, double threads, double batchThreads,
                            int imageMinTokens, int imageMaxTokens) {}

}
