// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Estimates the inference memory of a GGUF model in llama.cpp.
 * The estimate covers the weights, the KV cache, the logits and the other compute buffers of the model.
 * The constants come from measurements of llama.cpp b12563 in Triton's llama.cpp backend, and of llama.cpp b8194 in jllama 4.9.3.
 * The jllama library runs llama.cpp in the JVM of the container.
 * With layers offloaded to a GPU, part of the weights, the KV cache and the compute buffers is in GPU memory instead.
 * So the estimate can be too high on GPU nodes.
 *
 * @author glebashnik
 */
final class LlamacppMemoryEstimator {

    private static final long MIB = 1024L * 1024;

    private static final long DEFAULT_FILE_SIZE = 300 * MIB;

    // Covers the other compute buffers of llama.cpp, which took at most 117 MiB for the measured models.
    private static final long COMPUTE_BUFFERS = 128 * MIB;

    // The estimate assumes llama.cpp's default type of the KV cache, f16.
    // The configs of the llama.cpp runtimes have no option for the cache type.
    private static final int BYTES_PER_KEY_VALUE_ELEMENT = 2;

    private static final int BYTES_PER_LOGIT = 4;

    // llama.cpp rounds the context up to a multiple of 256 tokens.
    // Then it rounds the context of each sequence up too.
    // See the constructor of llama_context.
    private static final int CONTEXT_PADDING = 256;

    // llama.cpp's default batch sizes, which jllama keeps when it gets no batch sizes.
    private static final int DEFAULT_LOGICAL_BATCH_SIZE = 2048;
    private static final int DEFAULT_PHYSICAL_BATCH_SIZE = 512;

    // Caps the estimate, since a corrupt file can give an estimate which does not fit in a long.
    // The cap exceeds the memory of any node, and a sum of many capped estimates still fits in a long.
    private static final double MAX_ESTIMATE = 1L << 50;

    // Leaves out the KV cache for the architectures which have none in llama.cpp b12563, see llama_model::create_memory.
    // The estimate still counts a KV cache for non-causal LFM2 and LFM3 models, which have none in llama.cpp b12563.
    // Recurrent models and other models without attention heads have 0 key and value elements per token.
    private static final Set<String> ARCHITECTURES_WITHOUT_KV_CACHE = Set.of(
            "bert", "jina-bert-v2", "jina-bert-v3", "nomic-bert", "nomic-bert-moe", "neo-bert", "eurobert",
            "wavtokenizer-dec", "modern-bert", "gemma-embedding", "gemma-embedding2", "dream", "llada", "llada-moe",
            "rnd1", "clef", "kokoro", "tiny-voca");

    private LlamacppMemoryEstimator() {}

    /**
     * Returns the estimated memory of the weights of a GGUF file of the given size, in bytes.
     * llama.cpp loads the weights of the file into memory, so the estimate is the file size.
     * A file of unknown size is estimated as a file of 300 MiB.
     */
    static long estimateWeights(OptionalLong fileSize) {
        return fileSize.orElse(DEFAULT_FILE_SIZE);
    }

    /**
     * Returns the estimated inference memory of a GGUF embedding model in Triton's llama.cpp backend, in bytes.
     * Triton's llama.cpp backend gives each of the parallel sequences an equal part of the context size.
     * With a context size of 0, llama.cpp b12563 gives each parallel sequence the trained context length of the model.
     * llama.cpp sets this context in {@code common_fit_params}, unless the KV cache is unified.
     * On a host with too little memory, {@code common_fit_params} may shrink the context, but the estimate counts the whole context.
     * llama.cpp b12563 keeps no logits for pooled embeddings, unlike llama.cpp b8194 in jllama.
     * For token embeddings, llama.cpp b12563 keeps the logits of every token of a batch twice.
     * One copy is in the compute buffer, and the other one is in the output buffer.
     * The architectures without a KV cache in {@link #ARCHITECTURES_WITHOUT_KV_CACHE} have no logits in the estimate.
     * Without metadata, the estimate leaves out the KV cache and the logits.
     *
     * @param logicalBatchSize the logical batch size which llama-server gets, or 0 or less for llama.cpp's default
     * @param physicalBatchSize the physical batch size which llama-server gets, or 0 or less for llama.cpp's default
     * @param tokenEmbeddings whether the pooling type is NONE, which gives an embedding of each token
     */
    static long estimateEmbedderInTriton(OptionalLong fileSize, Optional<GgufMetadata> metadata, int contextSize, int parallel,
                                         int logicalBatchSize, int physicalBatchSize, boolean tokenEmbeddings) {
        int sequences = Math.max(1, parallel);
        double memory = estimateWeights(fileSize) + COMPUTE_BUFFERS;
        if (metadata.isPresent() && ! ARCHITECTURES_WITHOUT_KV_CACHE.contains(metadata.get().architecture())) {
            double contextTokens = contextSize > 0 ? (double) Math.max(1, contextSize / sequences) * sequences
                                                   : (double) metadata.get().contextLength() * sequences;
            memory += keyValueCacheInBytes(metadata.get(), contextTokens, sequences);

            if (tokenEmbeddings) {
                // For embeddings, llama-server lowers the logical batch size to the physical one.
                double batchTokens = Math.min(contextTokens, Math.min(batchSizeOrDefault(logicalBatchSize, DEFAULT_LOGICAL_BATCH_SIZE),
                                                                      batchSizeOrDefault(physicalBatchSize, DEFAULT_PHYSICAL_BATCH_SIZE)));
                memory += 2 * logitsInBytes(metadata.get(), batchTokens);
            }
        }
        return (long) Math.min(memory, MAX_ESTIMATE);
    }

    /**
     * Returns the estimated inference memory of a GGUF embedding model in llama.cpp in jllama, in bytes.
     * For embeddings, llama.cpp in jllama keeps the logits of every token of the largest logical batch so far.
     * llama.cpp also keeps the logits of one physical batch in its compute buffer.
     *
     * @param parallel the number of parallel sequences which jllama gets
     * @param logicalBatchSize the logical batch size which jllama gets, or 0 or less for llama.cpp's default
     * @param physicalBatchSize the physical batch size which jllama gets, or 0 or less for llama.cpp's default
     */
    static long estimateEmbedderInJllama(OptionalLong fileSize, Optional<GgufMetadata> metadata, int contextSize, int parallel,
                                         int logicalBatchSize, int physicalBatchSize) {
        return estimateInJllama(fileSize, metadata, contextSize, parallel, logicalBatchSize, physicalBatchSize, true);
    }

    /**
     * Returns the estimated inference memory of a GGUF text generation model in llama.cpp in jllama, in bytes.
     * The estimate uses the default batch sizes of llama.cpp.
     * llama.cpp keeps the logits of one physical batch in its compute buffer.
     *
     * @param parallel the number of parallel sequences which jllama gets
     */
    static long estimateTextGeneratorInJllama(OptionalLong fileSize, Optional<GgufMetadata> metadata, int contextSize, int parallel) {
        return estimateInJllama(fileSize, metadata, contextSize, parallel, 0, 0, false);
    }

    /**
     * With a context size of 0, the parallel sequences share the trained context length of the model.
     * The logits hold one value for each token of a batch and each token of the vocabulary.
     * llama.cpp limits the logical batch of a causal model to the context, and the physical batch to the logical batch.
     * llama.cpp limits the batches before it rounds the context, so the limit is the context without rounding.
     * llama.cpp b8194 also reserves logits for models without a KV cache, such as BERT models.
     * BERT models write no logits, so the pages of the reserved logits never become resident.
     * The estimate also leaves out the logits of the other architectures without a KV cache, such as diffusion models.
     * Without metadata, the estimate leaves out the KV cache and the logits.
     */
    private static long estimateInJllama(OptionalLong fileSize, Optional<GgufMetadata> metadata, int contextSize, int parallel,
                                         int logicalBatchSize, int physicalBatchSize, boolean embedding) {
        double memory = estimateWeights(fileSize) + COMPUTE_BUFFERS;
        if (metadata.isPresent() && ! ARCHITECTURES_WITHOUT_KV_CACHE.contains(metadata.get().architecture())) {
            double contextTokens = contextSize > 0 ? contextSize : metadata.get().contextLength();
            memory += keyValueCacheInBytes(metadata.get(), contextTokens, Math.max(1, parallel));

            double logicalBatchTokens = Math.min(contextTokens, batchSizeOrDefault(logicalBatchSize, DEFAULT_LOGICAL_BATCH_SIZE));
            double physicalBatchTokens = Math.min(logicalBatchTokens, batchSizeOrDefault(physicalBatchSize, DEFAULT_PHYSICAL_BATCH_SIZE));
            memory += logitsInBytes(metadata.get(), embedding ? logicalBatchTokens + physicalBatchTokens : physicalBatchTokens);
        }
        return (long) Math.min(memory, MAX_ESTIMATE);
    }

    // Computes the KV cache as llama.cpp allocates it for separate sequences.
    // Triton's llama.cpp backend and jllama set the number of sequences, and do not unify their KV cache.
    // Each sequence gets an equal part of the rounded context, rounded up again.
    private static double keyValueCacheInBytes(GgufMetadata metadata, double contextTokens, int sequences) {
        double sequenceTokens = padded(Math.floor(padded(contextTokens) / sequences));
        return sequenceTokens * sequences * metadata.keyValueElementsPerToken() * BYTES_PER_KEY_VALUE_ELEMENT;
    }

    private static double logitsInBytes(GgufMetadata metadata, double tokens) {
        return tokens * metadata.vocabularySize() * BYTES_PER_LOGIT;
    }

    private static int batchSizeOrDefault(int batchSize, int defaultBatchSize) {
        return batchSize > 0 ? batchSize : defaultBatchSize;
    }

    private static double padded(double tokens) {
        return Math.ceil(tokens / CONTEXT_PADDING) * CONTEXT_PADDING;
    }

}
