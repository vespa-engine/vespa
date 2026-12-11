// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.vespa.model.container.ApplicationContainerCluster;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The spec of a GGUF model of a {@code GgufEmbedder}, with its multimodal projector, if any.
 * llama.cpp loads it in the container or in Triton's llama.cpp backend, as the cluster decides.
 *
 * @author glebashnik
 */
public record GgufModelSpec(MlModelFile file, Optional<MlModelFile> projectorFile, LlamacppModelOptions options) implements MlModelSpec {

    private static final long DEFAULT_FILE_SIZE = 300L * 1024 * 1024;

    public GgufModelSpec {
        Objects.requireNonNull(file);
        Objects.requireNonNull(projectorFile);
        Objects.requireNonNull(options);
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
        return new Identity(loadedFiles(cluster).stream().map(loadedFile -> properties.apply(loadedFile).identity()).toList(), options);
    }

    @Override
    public long estimatedInferenceMemoryInBytes(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        return loadedFiles(cluster).stream()
                                   .mapToLong(loadedFile -> estimatedInferenceMemoryInBytes(properties.apply(loadedFile).sizeInBytes()))
                                   .sum();
    }

    @Override
    public List<MlModelFile> filesOfUnknownSize(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties) {
        return loadedFiles(cluster).stream()
                                   .filter(loadedFile -> properties.apply(loadedFile).sizeInBytes().isEmpty())
                                   .toList();
    }

    /**
     * Returns the estimated inference memory of a GGUF file with the given size in llama.cpp, in bytes.
     * llama.cpp loads the weights of the file into memory, so the estimate is the file size.
     * With layers offloaded to a GPU, part of the weights is in GPU memory instead, so the estimate can be too high on GPU nodes.
     * The estimate leaves out the KV cache.
     * The size of the KV cache depends on the context size and the number of parallel sequences,
     * and on the numbers of layers and heads in the GGUF header, which the config model does not read.
     * A file of unknown size is estimated as a file of 300 MiB.
     */
    static long estimatedInferenceMemoryInBytes(OptionalLong fileSize) {
        return fileSize.orElse(DEFAULT_FILE_SIZE);
    }

    private record Identity(List<String> fileIdentities, LlamacppModelOptions options) {}

}
