// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author glebashnik
 */
class LlamacppMemoryEstimatorTest {

    private static final long COMPUTE_BUFFERS = 128L * 1024 * 1024;

    // 1000 key and value elements per token take 2000 bytes of KV cache per token in f16.
    // A vocabulary of 100 tokens takes 400 bytes of logits per token.
    private static final Optional<GgufMetadata> METADATA = Optional.of(new GgufMetadata("qwen3", 1024, 1000, 100));

    @Test
    void embedder_in_triton_gives_each_sequence_the_trained_context_without_a_context_size() {
        long estimate = LlamacppMemoryEstimator.estimateEmbedderInTriton(OptionalLong.of(2000), METADATA, 0, 2);

        assertEquals(2000 + COMPUTE_BUFFERS + 2 * 1024 * 2000, estimate);
    }

    @Test
    void embedder_in_triton_rounds_up_the_context_of_each_sequence() {
        long estimate = LlamacppMemoryEstimator.estimateEmbedderInTriton(OptionalLong.of(2000), METADATA, 512, 4);

        // Each of the 4 sequences gets 512 / 4 = 128 tokens, which llama.cpp rounds up to 256.
        assertEquals(2000 + COMPUTE_BUFFERS + 4 * 256 * 2000, estimate);
    }

    @Test
    void embedder_in_jllama_shares_the_trained_context_without_a_context_size() {
        long estimate = LlamacppMemoryEstimator.estimateEmbedderInJllama(OptionalLong.of(2000), METADATA, 0, 2, 0, 0);

        assertEquals(2000 + COMPUTE_BUFFERS + 1024 * 2000 + (1024 + 512) * 400, estimate);
    }

    @Test
    void embedder_in_jllama_has_the_logits_of_its_physical_batch_size() {
        long estimate = LlamacppMemoryEstimator.estimateEmbedderInJllama(OptionalLong.of(2000), METADATA, 0, 1, 0, 256);

        assertEquals(2000 + COMPUTE_BUFFERS + 1024 * 2000 + (1024 + 256) * 400, estimate);
    }

    @Test
    void embedder_in_jllama_has_the_logits_of_its_logical_batch_size() {
        long estimate = LlamacppMemoryEstimator.estimateEmbedderInJllama(OptionalLong.of(2000), METADATA, 0, 1, 256, 0);

        // llama.cpp limits the physical batch of 512 tokens to the logical batch of 256 tokens.
        assertEquals(2000 + COMPUTE_BUFFERS + 1024 * 2000 + (256 + 256) * 400, estimate);
    }

    @Test
    void embedder_in_jllama_has_the_logits_of_at_most_its_context_size() {
        long estimate = LlamacppMemoryEstimator.estimateEmbedderInJllama(OptionalLong.of(2000), METADATA, 128, 1, 0, 0);

        // llama.cpp limits the batches to the context of 128 tokens.
        // Then it rounds the context of the KV cache up to 256 tokens.
        assertEquals(2000 + COMPUTE_BUFFERS + 256 * 2000 + (128 + 128) * 400, estimate);
    }

}
