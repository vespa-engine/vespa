// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import ai.vespa.embedding.config.GgufEmbedderConfig;

/**
 * The options which llama.cpp loads a GGUF model with, as the config of a {@code GgufEmbedder} sets them.
 * Triton's llama.cpp backend loads a separate model for each combination of these options.
 *
 * @author glebashnik
 */
public record LlamacppModelOptions(int parallel, int contextSize, int logicalMaxBatchSize, int physicalMaxBatchSize,
                                   int gpuLayers, GgufEmbedderConfig.PoolingType.Enum poolingType, int seed,
                                   double threads, double batchThreads,
                                   int imageMinTokens, int imageMaxTokens) {

    public static LlamacppModelOptions of(GgufEmbedderConfig config) {
        return new LlamacppModelOptions(config.parallel(), config.contextSize(), config.logicalMaxBatchSize(),
                                        config.physicalMaxBatchSize(), config.gpuLayers(), config.poolingType(), config.seed(),
                                        config.threads(), config.batchThreads(),
                                        config.imageMinTokens(), config.imageMaxTokens());
    }

}
