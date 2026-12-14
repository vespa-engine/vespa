// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.config.ModelReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * @author glebashnik
 */
class LlamacppModelOptionsTest {

    @Test
    void options_differ_when_the_context_size_differs() {
        assertNotEquals(LlamacppModelOptions.of(config().contextSize(512).build()),
                        LlamacppModelOptions.of(config().contextSize(1024).build()));
    }

    // TritonLlamacppRuntime leaves continuous batching out of the name of the model which Triton loads.
    @Test
    void options_are_equal_when_only_continuous_batching_differs() {
        assertEquals(LlamacppModelOptions.of(config().continuousBatching(true).build()),
                     LlamacppModelOptions.of(config().continuousBatching(false).build()));
    }

    private static GgufEmbedderConfig.Builder config() {
        return new GgufEmbedderConfig.Builder().embeddingModel(ModelReference.valueOf("models/model.gguf"));
    }

}
