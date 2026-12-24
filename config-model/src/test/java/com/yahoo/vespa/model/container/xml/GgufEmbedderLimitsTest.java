// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.xml;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.component.ComponentId;
import com.yahoo.vespa.model.container.component.GgufEmbedder;
import com.yahoo.vespa.model.test.utils.VespaModelCreatorWithMockPkg;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests the token limits, batch sizes and context size which the GGUF embedder derives.
 *
 * @author glebashnik
 */
public class GgufEmbedderLimitsTest {

    private static final String PROJECTOR = "<multimodal-projector url=\"https://example.invalid/mmproj.gguf\"/>";

    @Test
    void text_embedder_has_a_context_of_512_tokens() {
        var config = config("");

        assertEquals(511, config.maxPromptTokens());
        assertEquals(512, config.physicalMaxBatchSize());
        assertEquals(-1, config.logicalMaxBatchSize());
        assertEquals(512, config.contextSize());
        assertEquals(0, config.imageMaxTokens());
    }

    @Test
    void context_holds_max_tokens_and_one_more_token_for_each_parallel_sequence() {
        var config = config("<max-tokens>1000</max-tokens><concurrency>4</concurrency>");

        assertEquals(1000, config.physicalMaxBatchSize());
        assertEquals(4004, config.contextSize());
    }

    @Test
    void physical_batch_is_at_least_512_tokens() {
        var config = config("<max-tokens>100</max-tokens><concurrency>2</concurrency>");

        assertEquals(512, config.physicalMaxBatchSize());
        assertEquals(1024, config.contextSize());
    }

    @Test
    void physical_batch_is_a_multiple_of_concurrency() {
        var config = config("<max-tokens>1000</max-tokens><concurrency>3</concurrency>");

        assertEquals(1002, config.physicalMaxBatchSize());
        assertEquals(3006, config.contextSize());
    }

    @Test
    void logical_batch_holds_a_physical_batch_above_2048_tokens() {
        var config = config("<max-tokens>4096</max-tokens>");

        assertEquals(4096, config.physicalMaxBatchSize());
        assertEquals(4096, config.logicalMaxBatchSize());
        assertEquals(4097, config.contextSize());
    }

    @Test
    void image_gets_512_tokens() {
        var config = config(PROJECTOR);

        assertEquals(512, config.imageMaxTokens());
        assertEquals(1056, config.physicalMaxBatchSize());
        assertEquals(1057, config.contextSize());
    }

    @Test
    void image_gets_at_least_its_minimum_tokens() {
        var config = config(PROJECTOR + "<image-min-tokens>800</image-min-tokens>");

        assertEquals(800, config.imageMaxTokens());
        assertEquals(1600, config.physicalMaxBatchSize());
        assertEquals(1600, config.contextSize());
    }

    @Test
    void context_holds_the_text_and_the_given_image_tokens() {
        var config = config(PROJECTOR + "<max-tokens>256</max-tokens><image-max-tokens>1024</image-max-tokens><concurrency>2</concurrency>");

        assertEquals(1024, config.imageMaxTokens());
        assertEquals(2048, config.physicalMaxBatchSize());
        assertEquals(4096, config.contextSize());
    }

    @Test
    void image_gets_512_tokens_next_to_a_short_prompt() {
        var config = config(PROJECTOR + "<max-tokens>64</max-tokens>");

        assertEquals(512, config.imageMaxTokens());
        assertEquals(1024, config.physicalMaxBatchSize());
        assertEquals(1024, config.contextSize());
    }

    @Test
    void image_gets_512_tokens_next_to_a_long_prompt() {
        var config = config(PROJECTOR + "<max-tokens>8192</max-tokens>");

        assertEquals(512, config.imageMaxTokens());
        assertEquals(8736, config.physicalMaxBatchSize());
        assertEquals(8737, config.contextSize());
    }

    @Test
    void concurrency_sets_the_parallel_sequences() {
        var config = config("<concurrency>4</concurrency>");

        assertEquals(4, config.parallel());
        assertEquals(511, config.maxPromptTokens());
        assertEquals(512, config.physicalMaxBatchSize());
        assertEquals(2048, config.contextSize());
    }

    @Test
    void threads_set_both_thread_counts() {
        var config = config("<threads>4</threads>");

        assertEquals(4.0, config.threads());
        assertEquals(4.0, config.batchThreads());
    }

    @Test
    void given_limits_are_kept() {
        var config = config(PROJECTOR + "<image-max-tokens>280</image-max-tokens><max-tokens>4096</max-tokens>");

        assertEquals(280, config.imageMaxTokens());
        assertEquals(4096, config.maxPromptTokens());
        assertEquals(4408, config.physicalMaxBatchSize());
        assertEquals(4409, config.contextSize());
    }

    private static GgufEmbedderConfig config(String elements) {
        var services = """
                <services version="1.0">
                  <container id="container" version="1.0">
                    <component id="gguf" type="gguf-embedder">
                      <transformer-model url="https://example.invalid/model.gguf"/>
                      %s
                    </component>
                  </container>
                </services>
                """.formatted(elements);
        var cluster = new VespaModelCreatorWithMockPkg(null, services).create().getContainerClusters().get("container");
        var embedder = (GgufEmbedder) cluster.getComponentsMap().get(new ComponentId("gguf"));

        var builder = new GgufEmbedderConfig.Builder();
        embedder.getConfig(builder);
        return builder.build();
    }

}
