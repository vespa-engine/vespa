// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.xml;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.component.ComponentId;
import com.yahoo.vespa.model.container.component.GgufEmbedder;
import com.yahoo.vespa.model.test.utils.VespaModelCreatorWithMockPkg;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests the token limits of the GGUF embedder which services.xml leaves out.
 *
 * @author glebashnik
 */
public class GgufEmbedderLimitsTest {

    private static final String PROJECTOR = "<multimodal-projector url=\"https://example.invalid/mmproj.gguf\"/>";

    @Test
    void text_embedder_has_a_context_of_512_tokens() {
        var config = config("");

        assertEquals(512, config.maxPromptTokens());
        assertEquals(512, config.physicalMaxBatchSize());
        assertEquals(-1, config.logicalMaxBatchSize());
        assertEquals(512, config.contextSize());
        assertEquals(0, config.imageMaxTokens());
    }

    @Test
    void context_holds_max_tokens_for_each_parallel_sequence() {
        var config = config("<max-tokens>1000</max-tokens><parallel>4</parallel>");

        assertEquals(1000, config.physicalMaxBatchSize());
        assertEquals(4000, config.contextSize());
    }

    @Test
    void physical_batch_is_at_least_512_tokens() {
        var config = config("<max-tokens>100</max-tokens><parallel>2</parallel>");

        assertEquals(512, config.physicalMaxBatchSize());
        assertEquals(1024, config.contextSize());
    }

    @Test
    void physical_batch_is_a_multiple_of_parallel() {
        var config = config("<max-tokens>1000</max-tokens><parallel>3</parallel>");

        assertEquals(1002, config.physicalMaxBatchSize());
        assertEquals(3006, config.contextSize());
    }

    @Test
    void logical_batch_holds_a_physical_batch_above_2048_tokens() {
        var config = config("<max-tokens>4096</max-tokens>");

        assertEquals(4096, config.physicalMaxBatchSize());
        assertEquals(4096, config.logicalMaxBatchSize());
        assertEquals(4096, config.contextSize());
    }

    @Test
    void image_gets_max_tokens_like_the_text() {
        var config = config(PROJECTOR);

        assertEquals(512, config.imageMaxTokens());
        assertEquals(1056, config.physicalMaxBatchSize());
        assertEquals(1056, config.contextSize());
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
        var config = config(PROJECTOR + "<max-tokens>256</max-tokens><image-max-tokens>1024</image-max-tokens><parallel>2</parallel>");

        assertEquals(1024, config.imageMaxTokens());
        assertEquals(2048, config.physicalMaxBatchSize());
        assertEquals(4096, config.contextSize());
    }

    @Test
    void context_holds_a_given_physical_batch() {
        var config = config("<max-tokens>256</max-tokens><physical-max-batch-size>1024</physical-max-batch-size>");

        assertEquals(1024, config.physicalMaxBatchSize());
        assertEquals(-1, config.logicalMaxBatchSize());
        assertEquals(1024, config.contextSize());
    }

    @Test
    void given_context_limits_the_physical_batch() {
        var config = config("<max-tokens>300</max-tokens><context-size>800</context-size><parallel>2</parallel>");

        assertEquals(400, config.physicalMaxBatchSize());
        assertEquals(800, config.contextSize());
    }

    @Test
    void given_context_keeps_the_physical_batch_at_the_longest_input() {
        var config = config("<max-tokens>512</max-tokens><context-size>1536</context-size><parallel>3</parallel>");

        assertEquals(513, config.physicalMaxBatchSize());
        assertEquals(1536, config.contextSize());
    }

    @Test
    void given_context_raises_max_tokens_to_fill_a_sequence() {
        var config = config("<context-size>8192</context-size><parallel>2</parallel>");

        assertEquals(4096, config.maxPromptTokens());
        assertEquals(4096, config.physicalMaxBatchSize());
        assertEquals(4096, config.logicalMaxBatchSize());
        assertEquals(8192, config.contextSize());
    }

    @Test
    void given_context_lowers_max_tokens_to_fit_a_sequence() {
        var config = config("<context-size>1024</context-size><parallel>4</parallel>");

        assertEquals(256, config.maxPromptTokens());
        assertEquals(256, config.physicalMaxBatchSize());
        assertEquals(1024, config.contextSize());
    }

    @Test
    void given_context_lowers_max_tokens_to_a_physical_batch_that_parallel_divides() {
        var config = config("<context-size>1536</context-size><parallel>3</parallel>");

        assertEquals(510, config.maxPromptTokens());
        assertEquals(510, config.physicalMaxBatchSize());
        assertEquals(1536, config.contextSize());
    }

    @Test
    void text_and_image_share_a_given_context() {
        var config = config(PROJECTOR + "<context-size>4096</context-size><parallel>4</parallel>");

        assertEquals(496, config.maxPromptTokens());
        assertEquals(496, config.imageMaxTokens());
        assertEquals(1024, config.physicalMaxBatchSize());
        assertEquals(4096, config.contextSize());
    }

    @Test
    void image_gets_its_minimum_in_a_given_context() {
        var config = config(PROJECTOR + "<image-min-tokens>800</image-min-tokens><context-size>1024</context-size>");

        assertEquals(192, config.maxPromptTokens());
        assertEquals(800, config.imageMaxTokens());
    }

    @Test
    void image_gets_the_rest_of_a_given_context() {
        var config = config(PROJECTOR + "<max-tokens>512</max-tokens><context-size>2048</context-size><parallel>2</parallel>");

        assertEquals(512, config.maxPromptTokens());
        assertEquals(480, config.imageMaxTokens());
        assertEquals(1024, config.physicalMaxBatchSize());
    }

    @Test
    void image_gets_at_least_256_tokens_next_to_a_short_prompt() {
        var config = config(PROJECTOR + "<max-tokens>64</max-tokens>");

        assertEquals(256, config.imageMaxTokens());
        assertEquals(512, config.physicalMaxBatchSize());
        assertEquals(512, config.contextSize());
    }

    @Test
    void image_gets_at_least_256_tokens_in_a_small_context() {
        var config = config(PROJECTOR + "<context-size>1024</context-size><parallel>2</parallel>");

        assertEquals(224, config.maxPromptTokens());
        assertEquals(256, config.imageMaxTokens());
        assertEquals(512, config.physicalMaxBatchSize());
    }

    @Test
    void given_logical_batch_lowers_max_tokens() {
        var config = config("<logical-max-batch-size>1024</logical-max-batch-size><context-size>8192</context-size>");

        assertEquals(1024, config.maxPromptTokens());
        assertEquals(1024, config.physicalMaxBatchSize());
        assertEquals(1024, config.logicalMaxBatchSize());
    }

    @Test
    void context_without_room_for_text_next_to_a_given_image_fails() {
        var e = assertThrows(IllegalArgumentException.class,
                             () -> config(PROJECTOR + "<image-max-tokens>990</image-max-tokens><context-size>1024</context-size>"));

        assertEquals("GGUF embedder 'gguf' in cluster 'container': context-size 1024 gives 1024 per parallel sequence " +
                     "(parallel 1), which is below the 1534 tokens of an input with an image (max-tokens 512, " +
                     "image-max-tokens 990 and up to 32 image marker tokens): llama.cpp rejects an input which does not fit in its sequence",
                     e.getMessage());
    }

    @Test
    void given_physical_batch_lowers_max_tokens() {
        var config = config("<physical-max-batch-size>256</physical-max-batch-size>");

        assertEquals(256, config.maxPromptTokens());
        assertEquals(256, config.contextSize());
    }

    @Test
    void given_limits_are_kept() {
        var config = config(PROJECTOR + """
                <image-max-tokens>280</image-max-tokens>
                <max-tokens>4096</max-tokens>
                <parallel>2</parallel>
                <context-size>16384</context-size>
                <logical-max-batch-size>1024</logical-max-batch-size>
                <physical-max-batch-size>8192</physical-max-batch-size>
                """);

        assertEquals(280, config.imageMaxTokens());
        assertEquals(4096, config.maxPromptTokens());
        assertEquals(16384, config.contextSize());
        assertEquals(1024, config.logicalMaxBatchSize());
        assertEquals(8192, config.physicalMaxBatchSize());
    }

    @Test
    void context_below_max_tokens_per_sequence_fails() {
        var e = assertThrows(IllegalArgumentException.class,
                             () -> config("<max-tokens>512</max-tokens><context-size>1024</context-size><parallel>4</parallel>"));

        assertEquals("GGUF embedder 'gguf' in cluster 'container': context-size 1024 gives 256 per parallel sequence " +
                     "(parallel 4), which is below max-tokens 512: llama.cpp rejects an input which does not fit in its sequence",
                     e.getMessage());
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
