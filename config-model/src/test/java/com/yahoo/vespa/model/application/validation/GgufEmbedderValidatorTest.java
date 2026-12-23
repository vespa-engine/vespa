// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.config.ModelReference;
import com.yahoo.config.application.api.DeployLogger;
import com.yahoo.config.model.NullConfigModelRegistry;
import com.yahoo.config.model.api.ApplicationClusterEndpoint;
import com.yahoo.config.model.api.ContainerEndpoint;
import com.yahoo.config.model.api.SidecarProvider;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.config.model.deploy.TestProperties;
import com.yahoo.config.model.provision.InMemoryProvisioner;
import com.yahoo.config.model.test.MockApplicationPackage;
import com.yahoo.config.provision.DockerImage;
import com.yahoo.config.provision.Environment;
import com.yahoo.config.provision.NodeResources;
import com.yahoo.config.provision.RegionName;
import com.yahoo.config.provision.SidecarSpec;
import com.yahoo.config.provision.SystemName;
import com.yahoo.config.provision.Zone;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.test.utils.DeployLoggerStub;
import org.junit.jupiter.api.Test;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author ingridhabrekke
 * @author glebashnik
 */
class GgufEmbedderValidatorTest {

    private static final String FOR_BOTH = "a <prompt-template> without <query> and <document> is for both queries and documents";

    private static final SidecarSpec TRITON_SIDECAR = SidecarSpec.builder()
            .id(0)
            .name(SidecarProvider.TRITON_SIDECAR_NAME)
            .image(DockerImage.fromString("example.invalid/test/triton:1.0"))
            .minCpu(1)
            .build();

    @Test
    void default_options_are_supported() {
        assertEquals(List.of(), unsupportedOptions(config()));
    }

    @Test
    void pooling_type_none_is_unsupported() {
        assertEquals(List.of("pooling-strategy none: Vespa Cloud returns only pooled embeddings. " +
                             "Set a pooling strategy, or leave it out for a model that has one"),
                     unsupportedOptions(config().poolingType(GgufEmbedderConfig.PoolingType.Enum.NONE)));
    }

    @Test
    void each_parallel_sequence_must_hold_the_micro_batch() {
        assertEquals(List.of("context-size 2048 gives 512 per parallel sequence (parallel 4), which is below " +
                             "physical-max-batch-size 1024: each sequence must hold a whole input"),
                     unsupportedOptions(config().contextSize(2048).parallel(4).physicalMaxBatchSize(1024)));
        assertEquals(List.of("context-size 1024 gives 256 per parallel sequence (parallel 4), which is below " +
                             "llama.cpp's default physical-max-batch-size 512: each sequence must hold a whole input"),
                     unsupportedOptions(config().contextSize(1024).parallel(4)));
        assertEquals(List.of(), unsupportedOptions(config().contextSize(4096).parallel(4).physicalMaxBatchSize(1024)));
    }

    @Test
    void parallel_must_divide_the_micro_batch() {
        assertEquals(List.of("parallel 3 must divide physical-max-batch-size 1024"),
                     unsupportedOptions(config().parallel(3).physicalMaxBatchSize(1024)));
        assertEquals(List.of("parallel 3 must divide llama.cpp's default physical-max-batch-size 512"),
                     unsupportedOptions(config().parallel(3)));
    }

    @Test
    void image_tokens_above_half_the_micro_batch_are_lowered() {
        assertEquals(Optional.empty(), GgufEmbedderValidator.loweredImageTokens(withMultimodalProjector().build()));
        assertEquals(Optional.empty(), GgufEmbedderValidator.loweredImageTokens(
                withMultimodalProjector().imageMinTokens(250).imageMaxTokens(280).physicalMaxBatchSize(2048).build()));

        assertEquals(Optional.of("image-max-tokens 280 is above half of " +
                                 "llama.cpp's default physical-max-batch-size 512, so llama.cpp lowers it to 256 " +
                                 "for a model which reads the prompt in one micro-batch, such as a non-causal model"),
                     GgufEmbedderValidator.loweredImageTokens(withMultimodalProjector().imageMinTokens(250).imageMaxTokens(280).build()));
        assertEquals(Optional.of("image-max-tokens 600 is above half of " +
                                 "physical-max-batch-size 512, so llama.cpp lowers it to 256 " +
                                 "for a model which reads the prompt in one micro-batch, such as a non-causal model, " +
                                 "and to 512 for a projector which needs non-causal attention"),
                     GgufEmbedderValidator.loweredImageTokens(withMultimodalProjector().imageMaxTokens(600).physicalMaxBatchSize(512).build()));

        assertEquals(Optional.of("image-min-tokens 300 is above half of " +
                                 "llama.cpp's default physical-max-batch-size 512, so llama.cpp lowers it to 256 " +
                                 "for a model which reads the prompt in one micro-batch, such as a non-causal model"),
                     GgufEmbedderValidator.loweredImageTokens(withMultimodalProjector().imageMinTokens(300).build()));
    }

    @Test
    void context_below_max_tokens_per_sequence_is_invalid() {
        assertEquals(Optional.of("context-size 1024 gives 256 per parallel sequence (parallel 4), which is below max-tokens 512: " +
                                 "llama.cpp rejects an input which does not fit in its sequence"),
                     GgufEmbedderValidator.tooSmallContext(config().contextSize(1024).parallel(4).maxPromptTokens(512).build(), false));

        assertEquals(Optional.empty(), GgufEmbedderValidator.tooSmallContext(config().contextSize(2048).parallel(4).maxPromptTokens(512).build(), false));
        assertEquals(Optional.empty(), GgufEmbedderValidator.tooSmallContext(config().build(), false));
        assertEquals(Optional.empty(), GgufEmbedderValidator.tooSmallContext(config().contextSize(1024).maxPromptTokens(0).build(), false));
    }

    @Test
    void context_below_an_input_with_an_image_is_invalid() {
        assertEquals(Optional.of("context-size 1024 gives 1024 per parallel sequence (parallel 1), which is below the 1056 tokens " +
                                 "of an input with an image (max-tokens 512, image-max-tokens 512 and up to 32 image marker tokens): " +
                                 "llama.cpp rejects an input which does not fit in its sequence"),
                     GgufEmbedderValidator.tooSmallContext(withMultimodalProjector().maxPromptTokens(512).imageMaxTokens(512).contextSize(1024).build(), true));

        assertEquals(Optional.empty(), GgufEmbedderValidator.tooSmallContext(
                withMultimodalProjector().maxPromptTokens(512).imageMaxTokens(512).contextSize(1056).build(), true));
        assertEquals(Optional.empty(), GgufEmbedderValidator.tooSmallContext(withMultimodalProjector().contextSize(1024).build(), true));
    }

    @Test
    void context_below_an_input_with_an_image_is_valid_for_an_embedder_which_takes_no_images() {
        assertEquals(Optional.empty(), GgufEmbedderValidator.tooSmallContext(
                withMultimodalProjector().maxPromptTokens(512).imageMaxTokens(512).contextSize(1024).build(), false));
    }

    @Test
    void minimum_image_tokens_above_the_maximum_are_invalid() {
        assertEquals(Optional.of("image-min-tokens 300 is above image-max-tokens 200"),
                     GgufEmbedderValidator.invalidImageTokens(withMultimodalProjector().imageMinTokens(300).imageMaxTokens(200).build()));

        assertEquals(Optional.empty(), GgufEmbedderValidator.invalidImageTokens(
                withMultimodalProjector().imageMinTokens(200).imageMaxTokens(200).build()));
        assertEquals(Optional.empty(), GgufEmbedderValidator.invalidImageTokens(withMultimodalProjector().imageMinTokens(300).build()));
        assertEquals(Optional.empty(), GgufEmbedderValidator.invalidImageTokens(config().imageMinTokens(300).imageMaxTokens(200).build()));
    }

    @Test
    void image_options_without_a_projector_are_unused() {
        assertEquals(Optional.empty(), GgufEmbedderValidator.unusedImageOptions(config().build()));
        assertEquals(Optional.empty(), GgufEmbedderValidator.unusedImageOptions(
                withMultimodalProjector().imageMinTokens(250).imageMaxTokens(280).build()));

        assertEquals(Optional.of("image-min-tokens has no effect without a multimodal-projector"),
                     GgufEmbedderValidator.unusedImageOptions(config().imageMinTokens(250).build()));
        assertEquals(Optional.of("image-min-tokens, image-max-tokens have no effect without a multimodal-projector"),
                     GgufEmbedderValidator.unusedImageOptions(config().imageMinTokens(250).imageMaxTokens(280).build()));
    }

    @Test
    void image_tokens_without_a_projector_are_not_lowered() {
        assertEquals(Optional.empty(), GgufEmbedderValidator.loweredImageTokens(
                config().imageMinTokens(250).imageMaxTokens(280).build()));
    }

    @Test
    void parallel_below_1_is_unsupported() {
        assertEquals(List.of("parallel 0 is below 1"), unsupportedOptions(config().parallel(0)));
    }

    @Test
    void rejects_unsupported_options_of_gguf_embedder_type_in_triton() {
        var services = services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <pooling-strategy>none</pooling-strategy>
                </component>
                """);
        var exception = assertThrows(IllegalArgumentException.class, () -> validate(services, true));
        assertEquals("GGUF embedder 'gguf' in cluster 'container' has options that Vespa Cloud does not support: " +
                     "pooling-strategy none: Vespa Cloud returns only pooled embeddings. " +
                     "Set a pooling strategy, or leave it out for a model that has one",
                     exception.getMessage());
    }

    @Test
    void rejects_unsupported_options_of_gguf_embedder_class_in_triton() {
        var services = services("""
                <component id="gguf" class="ai.vespa.embedding.GgufEmbedder" bundle="model-integration">
                  <config name="ai.vespa.embedding.config.gguf-embedder">
                    <embeddingModel url="https://example.invalid/model.gguf"/>
                    <parallel>3</parallel>
                  </config>
                </component>
                """);
        var exception = assertThrows(IllegalArgumentException.class, () -> validate(services, true));
        assertEquals("GGUF embedder 'gguf' in cluster 'container' has options that Vespa Cloud does not support: " +
                     "parallel 3 must divide llama.cpp's default physical-max-batch-size 512",
                     exception.getMessage());
    }

    @Test
    void rejects_a_context_below_an_input_with_an_image_in_triton() {
        var services = services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                  <max-tokens>512</max-tokens>
                  <image-max-tokens>512</image-max-tokens>
                  <context-size>2048</context-size>
                  <parallel>2</parallel>
                </component>
                """);
        var exception = assertThrows(IllegalArgumentException.class, () -> validate(services, true));
        assertEquals("GGUF embedder 'gguf' in cluster 'container': context-size 2048 gives 1024 per parallel sequence (parallel 2), " +
                     "which is below the 1056 tokens of an input with an image (max-tokens 512, image-max-tokens 512 " +
                     "and up to 32 image marker tokens): llama.cpp rejects an input which does not fit in its sequence",
                     exception.getMessage());
    }

    @Test
    void rejects_a_context_without_a_physical_batch_for_the_longest_input_in_triton() {
        var services = services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <max-tokens>512</max-tokens>
                  <context-size>1536</context-size>
                  <parallel>3</parallel>
                </component>
                """);
        var exception = assertThrows(IllegalArgumentException.class, () -> validate(services, true));
        assertEquals("GGUF embedder 'gguf' in cluster 'container' has options that Vespa Cloud does not support: " +
                     "context-size 1536 gives 512 per parallel sequence (parallel 3), which is below physical-max-batch-size 513: " +
                     "each sequence must hold a whole input",
                     exception.getMessage());
    }

    @Test
    void rejects_a_context_without_room_for_text_next_to_a_given_image_in_triton() {
        var services = services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                  <image-max-tokens>990</image-max-tokens>
                  <context-size>1024</context-size>
                </component>
                """);
        var exception = assertThrows(IllegalArgumentException.class, () -> validate(services, true));
        assertEquals("GGUF embedder 'gguf' in cluster 'container': context-size 1024 gives 1024 per parallel sequence " +
                     "(parallel 1), which is below the 1534 tokens of an input with an image (max-tokens 512, " +
                     "image-max-tokens 990 and up to 32 image marker tokens): llama.cpp rejects an input which does not fit in its sequence",
                     exception.getMessage());

        validate(services, false);
    }

    @Test
    void accepts_a_given_context_without_max_tokens_in_triton() {
        validate(services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <context-size>1536</context-size>
                  <parallel>3</parallel>
                </component>
                """), true);
        validate(services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                  <context-size>2048</context-size>
                  <parallel>2</parallel>
                </component>
                """), true);
    }

    @Test
    void accepts_the_same_options_without_triton() {
        var services = services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <pooling-strategy>none</pooling-strategy>
                  <parallel>3</parallel>
                </component>
                """);
        validate(services, false);
    }

    @Test
    void warns_about_a_projector_on_vespa_cloud_without_triton() {
        var services = services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                </component>
                """);
        var warning = new DeployLoggerStub.LogEntry(
                Level.WARNING, "GGUF embedder 'gguf' in cluster 'container' embeds text only: " +
                               "image embedding with a multimodal projector is not available for this cluster");

        var withoutTriton = new DeployLoggerStub();
        validate(services, false, withoutTriton);
        assertTrue(withoutTriton.entries.contains(warning), withoutTriton.entries.toString());

        var withTriton = new DeployLoggerStub();
        validate(services, true, withTriton);
        assertFalse(withTriton.entries.contains(warning), withTriton.entries.toString());
    }

    @Test
    void warns_about_a_projector_on_self_hosted_vespa() {
        var services = selfHostedServices("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                </component>
                """);
        var warning = new DeployLoggerStub.LogEntry(
                Level.WARNING, "GGUF embedder 'gguf' in cluster 'container' embeds text only: " +
                               "image embedding with a multimodal projector is available only on Vespa Cloud");
        var logger = new DeployLoggerStub();

        validateSelfHosted(services, logger);

        assertTrue(logger.entries.contains(warning), logger.entries.toString());
    }

    @Test
    void rejects_minimum_image_tokens_above_the_maximum() {
        var services = selfHostedServices("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                  <image-min-tokens>300</image-min-tokens>
                  <image-max-tokens>200</image-max-tokens>
                </component>
                """);

        var exception = assertThrows(IllegalArgumentException.class, () -> validateSelfHosted(services, new DeployLoggerStub()));

        assertEquals("GGUF embedder 'gguf' in cluster 'container': image-min-tokens 300 is above image-max-tokens 200",
                     exception.getMessage());
    }

    @Test
    void accepts_minimum_image_tokens_above_the_maximum_without_a_projector() {
        var services = selfHostedServices("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <image-min-tokens>300</image-min-tokens>
                  <image-max-tokens>200</image-max-tokens>
                </component>
                """);
        var warning = new DeployLoggerStub.LogEntry(
                Level.WARNING, "GGUF embedder 'gguf' in cluster 'container': " +
                               "image-min-tokens, image-max-tokens have no effect without a multimodal-projector");
        var logger = new DeployLoggerStub();

        validateSelfHosted(services, logger);

        assertTrue(logger.entries.contains(warning), logger.entries.toString());
    }

    @Test
    void accepts_a_small_context_of_gguf_embedder_class_without_max_tokens() {
        var services = selfHostedServices("""
                <component id="gguf" class="ai.vespa.embedding.GgufEmbedder" bundle="model-integration">
                  <config name="ai.vespa.embedding.config.gguf-embedder">
                    <embeddingModel url="https://example.invalid/model.gguf"/>
                    <contextSize>1024</contextSize>
                    <parallel>4</parallel>
                  </config>
                </component>
                """);
        assertDoesNotThrow(() -> validate(services, false));
    }

    @Test
    void rejects_several_projectors_of_gguf_embedder_class() {
        var services = selfHostedServices("""
                <component id="gguf" class="ai.vespa.embedding.GgufEmbedder" bundle="model-integration">
                  <config name="ai.vespa.embedding.config.gguf-embedder">
                    <embeddingModel url="https://example.invalid/model.gguf"/>
                    <multimodalProjector>
                      <item><model url="https://example.invalid/mmproj-1.gguf"/></item>
                      <item><model url="https://example.invalid/mmproj-2.gguf"/></item>
                    </multimodalProjector>
                  </config>
                </component>
                """);

        var exception = assertThrows(IllegalArgumentException.class, () -> validateSelfHosted(services, new DeployLoggerStub()));

        assertEquals("GGUF embedder 'gguf' in cluster 'container' takes at most one multimodal projector, but has 2",
                     exception.getMessage());
    }

    @Test
    void warns_about_image_options_without_a_projector() {
        var services = selfHostedServices("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <image-max-tokens>280</image-max-tokens>
                </component>
                """);
        var warning = new DeployLoggerStub.LogEntry(
                Level.WARNING, "GGUF embedder 'gguf' in cluster 'container': " +
                               "image-max-tokens has no effect without a multimodal-projector");
        var logger = new DeployLoggerStub();

        validateSelfHosted(services, logger);

        assertTrue(logger.entries.contains(warning), logger.entries.toString());
    }

    private static List<String> unsupportedOptions(GgufEmbedderConfig.Builder config) {
        return GgufEmbedderValidator.unsupportedOptions(config.build());
    }

    @Test
    void warns_about_inputs_without_a_prompt_template() {
        assertEquals(Optional.empty(), inputsWithoutPromptTemplate(config(), true));
        assertEquals(Optional.empty(),
                     inputsWithoutPromptTemplate(config().promptTemplateQuery("query: {text}")
                                                         .promptTemplateDocument("{text}")
                                                         .promptTemplateQuery("{image}").promptTemplateDocument("{image}")
                                                         .promptTemplateQuery("{image}{text}").promptTemplateDocument("{image}{text}"), true));

        assertEquals(Optional.of("has no prompt template for text inputs, image inputs, so these inputs are embedded as they are. " +
                                 "A template is used only for inputs with exactly its placeholders: " +
                                 "one with {text} and {image} is not used for text alone. " +
                                 "To embed such inputs as they are on purpose, add a template with only the placeholders, such as {text}"),
                     inputsWithoutPromptTemplate(config().promptTemplateQuery("query: {text} {image}")
                                                         .promptTemplateDocument("query: {text} {image}"), true));

        assertTrue(inputsWithoutPromptTemplate(config().applyChatTemplate(true)
                                                       .promptTemplateQuery("query: {text} {image}")
                                                       .promptTemplateDocument("query: {text} {image}"), true)
                           .orElseThrow().startsWith("has no prompt template for text inputs, image inputs, so these inputs are " +
                                                     "embedded as they are, inside the chat template. A template"));

        assertTrue(inputsWithoutPromptTemplate(config().promptTemplateQuery("query: {text}"), false)
                           .orElseThrow().startsWith("has no prompt template for text documents, so"));

        // Without images, image templates do not count, and inputs with images need none
        assertTrue(inputsWithoutPromptTemplate(config().promptTemplateQuery("{text} {image}").promptTemplateDocument("{text} {image}"),
                                               false)
                           .orElseThrow().startsWith("has no prompt template for text inputs, so"));
    }

    @Test
    void warns_about_prompt_text_with_indented_lines() {
        assertEquals(List.of(), indentedPromptText(config().promptTemplateQuery(" search_query: {text}")
                                                           .promptTemplateDocument(" search_query: {text}")
                                                           .promptTemplateQuery("Instruct: Find passages\nQuery:{text}")
                                                           .promptTemplateDocument("<|im_start|>user\n{text}<|im_end|>\n")
                                                           .systemPromptQuery("Represent the query.\n")));

        assertEquals(List.of("<prompt-template> '\\n    search_query: {text}\\n' has a line break followed by indentation. " +
                             "The text goes to the model as it is written, with its line breaks and indentation. " +
                             "If these come from the XML formatting, write the text on one line, or in CDATA without indentation"),
                     indentedPromptText(config().promptTemplateQuery("\n    search_query: {text}\n")
                                                .promptTemplateDocument("\n    search_query: {text}\n")));
        var warnings = indentedPromptText(config().promptTemplateQuery("Instruct: Find passages\n\tQuery:{text}")
                                                  .promptTemplateDocument("{text}")
                                                  .systemPromptQuery("\n  Represent the query.")
                                                  .systemPromptDocument("Represent the document."));
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("<prompt-template> for queries 'Instruct: Find passages\\n\\tQuery:{text}' has"));
        assertTrue(warnings.get(1).startsWith("<system-prompt> for queries '\\n  Represent the query.' has"));
        // A system prompt for both destinations gives one warning
        assertEquals(1, indentedPromptText(config().systemPromptQuery("a\n b").systemPromptDocument("a\n b")).size());
    }

    @Test
    void warns_about_prompt_templates_in_services() {
        var services = services("""
                <component id="gguf" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                  <prompt-template>
                    search_query: {text}
                  </prompt-template>
                  <prompt-template>
                    <document><![CDATA[<|im_start|>user
                {image}<|im_end|>
                ]]></document>
                  </prompt-template>
                </component>
                """);
        var logger = new DeployLoggerStub();

        validate(services, true, logger);

        var warnings = logger.entries.stream().filter(entry -> entry.level == Level.WARNING).map(entry -> entry.message).toList();
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("GGUF embedder 'gguf' in cluster 'container' has no prompt template for " +
                                              "image queries, text and image inputs, so"), warnings.get(0));
        // The CDATA template has line breaks without indentation, so only the first template gives a warning
        assertTrue(warnings.get(1).startsWith("GGUF embedder 'gguf' in cluster 'container': <prompt-template> " +
                                              "'\\n    search_query: {text}\\n  ' has a line break followed by indentation"),
                   warnings.get(1));
    }

    @Test
    void rejects_invalid_prompt_options() {
        var projector = new GgufEmbedderConfig.MultimodalProjector.Builder().model(ModelReference.valueOf("models/mmproj.gguf"));

        assertEquals(List.of(), invalidPromptOptions(config()));
        assertEquals(List.of(), invalidPromptOptions(config().multimodalProjector(projector)
                                                             .applyChatTemplate(true)
                                                             .systemPromptQuery("Find documents.")
                                                             .promptTemplateQuery("Query: {text}")
                                                             .promptTemplateDocument("Passage: {text}")
                                                             .promptTemplateQuery("{image}").promptTemplateDocument("{image}")));

        assertEquals(List.of("prompt template '{text} and {query}' has the unknown placeholder {query}: " +
                             "the placeholders are {text} and {image}",
                             "prompt template '{image} {image}' has the placeholder {image} more than once",
                             "prompt template 'query: ' has no placeholder: it must have {text}, {image} or both"),
                     invalidPromptOptions(config().multimodalProjector(projector)
                                                  .promptTemplateQuery("{text} and {query}").promptTemplateDocument("{text} and {query}")
                                                  .promptTemplateQuery("{image} {image}").promptTemplateDocument("{image} {image}")
                                                  .promptTemplateQuery("query: ")));

        assertEquals(List.of("there is more than one prompt template for text and image documents"),
                     invalidPromptOptions(config().multimodalProjector(projector)
                                                  .promptTemplateDocument("{text} {image}")
                                                  .promptTemplateDocument("{image}{text}")));
        assertEquals(List.of("there is more than one prompt template for text queries: " + FOR_BOTH),
                     invalidPromptOptions(config().promptTemplateQuery("Passage: {text}").promptTemplateDocument("Passage: {text}")
                                                  .promptTemplateQuery("Query: {text}")));
        assertEquals(List.of("there is more than one prompt template for text inputs: " + FOR_BOTH),
                     invalidPromptOptions(config().promptTemplateQuery("{text}").promptTemplateDocument("{text}")
                                                  .promptTemplateQuery("passage: {text}").promptTemplateDocument("passage: {text}")));

        assertEquals(List.of("prompt template 'Describe: {image}' has {image}, but there is no <multimodal-projector>"),
                     invalidPromptOptions(config().promptTemplateQuery("Describe: {image}").promptTemplateDocument("Describe: {image}")));

        assertEquals(List.of("<system-prompt> needs <apply-chat-template>true</apply-chat-template>, " +
                             "since the system prompt is a message of the chat template"),
                     invalidPromptOptions(config().systemPromptDocument("Represent the document.")));
    }

    @Test
    void rejects_invalid_prompt_options_of_gguf_embedder_class() {
        var services = services("""
                <component id="gguf" class="ai.vespa.embedding.GgufEmbedder" bundle="model-integration">
                  <config name="ai.vespa.embedding.config.gguf-embedder">
                    <embeddingModel url="https://example.invalid/model.gguf"/>
                    <promptTemplateQuery>
                      <item>{text}</item>
                      <item>query: {text}</item>
                    </promptTemplateQuery>
                    <systemPromptQuery>Find documents.</systemPromptQuery>
                  </config>
                </component>
                """);

        var exception = assertThrows(IllegalArgumentException.class, () -> validate(services, false));

        assertEquals("multiple errors:\n\t" +
                     "GGUF embedder 'gguf' in cluster 'container': there is more than one prompt template for text queries\n\t" +
                     "GGUF embedder 'gguf' in cluster 'container': <system-prompt> needs <apply-chat-template>true</apply-chat-template>, " +
                     "since the system prompt is a message of the chat template",
                     exception.getMessage());
    }

    private static List<String> invalidPromptOptions(GgufEmbedderConfig.Builder config) {
        return GgufEmbedderValidator.invalidPromptOptions(config.build());
    }

    private static List<String> indentedPromptText(GgufEmbedderConfig.Builder config) {
        return GgufEmbedderValidator.indentedPromptText(config.build());
    }

    private static Optional<String> inputsWithoutPromptTemplate(GgufEmbedderConfig.Builder config, boolean takesImages) {
        return GgufEmbedderValidator.inputsWithoutPromptTemplate(config.build(), takesImages);
    }

    private static GgufEmbedderConfig.Builder config() {
        return new GgufEmbedderConfig.Builder().embeddingModel(ModelReference.valueOf("models/embedder.gguf"));
    }

    private static GgufEmbedderConfig.Builder withMultimodalProjector() {
        var projector = new GgufEmbedderConfig.MultimodalProjector.Builder().model(ModelReference.valueOf("models/mmproj.gguf"));
        return config().multimodalProjector(projector);
    }

    private static String services(String components) {
        return """
               <services version="1.0">
                 <container id="container" version="1.0">
                   %s
                   <nodes count="2">
                     <resources vcpu="4" memory="16Gb" disk="125Gb"/>
                   </nodes>
                 </container>
               </services>
               """.formatted(components);
    }

    private static String selfHostedServices(String components) {
        return """
               <services version="1.0">
                 <container id="container" version="1.0">
                   %s
                 </container>
               </services>
               """.formatted(components);
    }

    private static void validate(String services, boolean useTriton) {
        validate(services, useTriton, new DeployLoggerStub());
    }

    private static void validate(String services, boolean useTriton, DeployLogger logger) {
        validate(new DeployState.Builder()
                         .deployLogger(logger)
                         .applicationPackage(new MockApplicationPackage.Builder().withServices(services).build())
                         .zone(new Zone(SystemName.PublicCd, Environment.prod, RegionName.from("us-east-1")))
                         .properties(new TestProperties().setHostedVespa(true).setMultitenant(true).setUseTriton(useTriton))
                         .modelHostProvisioner(new InMemoryProvisioner(8, new NodeResources(4, 16, 125, 1), false))
                         .endpoints(Set.of(new ContainerEndpoint("container", ApplicationClusterEndpoint.Scope.zone, List.of("container.example.invalid"))))
                         .sidecarProvider((clusterId, resources, needTriton) -> needTriton ? List.of(TRITON_SIDECAR) : List.of())
                         .build());
    }

    private static void validateSelfHosted(String services, DeployLogger logger) {
        validate(new DeployState.Builder()
                         .deployLogger(logger)
                         .applicationPackage(new MockApplicationPackage.Builder().withServices(services).build())
                         .properties(new TestProperties())
                         .build());
    }

    private static void validate(DeployState state) {
        try {
            var execution = (Validation.Execution) Validation.createContext(new VespaModel(new NullConfigModelRegistry(), state), state);
            new GgufEmbedderValidator().validate(execution);
            execution.throwIfFailed();
        } catch (IOException | SAXException e) {
            throw new RuntimeException(e);
        }
    }

}
