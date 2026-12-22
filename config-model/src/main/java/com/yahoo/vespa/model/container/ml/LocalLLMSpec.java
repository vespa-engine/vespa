// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import ai.vespa.llm.clients.LlmLocalClientConfig;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * The spec of the GGUF model of a {@code LocalLLM} component, which runs llama.cpp in the container.
 *
 * @param metadata the GGUF metadata of {@code file}, or empty if it is unknown
 * @author glebashnik
 */
public record LocalLLMSpec(MlModelFile file, LlmLocalClientConfig config, Optional<GgufMetadata> metadata) implements MlModelSpec {

    public LocalLLMSpec {
        Objects.requireNonNull(file);
        Objects.requireNonNull(config);
        Objects.requireNonNull(metadata);
    }

    @Override
    public String redactedId() { return file.redactedId(); }

    @Override
    public List<MlModelFile> files() { return List.of(file); }

    @Override
    public List<MlModelFile> loadedFiles(ApplicationContainerCluster cluster) { return files(); }

    // Each LocalLLM component loads its own copy of the model.
    @Override
    public boolean isSharedBetweenComponents(ApplicationContainerCluster cluster) { return false; }

    @Override
    public Record identity(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        return new Identity(properties.apply(file).identity(), config);
    }

    @Override
    public long estimatedInferenceMemoryInBytes(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        var fileSize = properties.apply(file).sizeInBytes();
        return LlamacppMemoryEstimator.estimateTextGeneratorInJllama(fileSize, metadata, config.contextSize(), config.parallelRequests());
    }

    @Override
    public List<MlModelFile> filesOfUnknownSize(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        return properties.apply(file).sizeInBytes().isEmpty() ? List.of(file) : List.of();
    }

    @Override
    public List<MlModelFile> filesOfUnknownMetadata() {
        return metadata.isEmpty() ? List.of(file) : List.of();
    }

    private record Identity(String fileIdentity, LlmLocalClientConfig config) {}

}
