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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author ingridhabrekke
 * @author glebashnik
 */
class GgufEmbedderValidatorTest {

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
                withMultimodalProjector().imageFirst(true).imageMinTokens(250).imageMaxTokens(280).build()));

        assertEquals(Optional.of("image-min-tokens has no effect without a multimodal-projector"),
                     GgufEmbedderValidator.unusedImageOptions(config().imageMinTokens(250).build()));
        assertEquals(Optional.of("image-first, image-min-tokens, image-max-tokens have no effect without a multimodal-projector"),
                     GgufEmbedderValidator.unusedImageOptions(config().imageFirst(true).imageMinTokens(250).imageMaxTokens(280).build()));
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
                  <image-first>true</image-first>
                  <image-max-tokens>280</image-max-tokens>
                </component>
                """);
        var warning = new DeployLoggerStub.LogEntry(
                Level.WARNING, "GGUF embedder 'gguf' in cluster 'container': " +
                               "image-first, image-max-tokens have no effect without a multimodal-projector");
        var logger = new DeployLoggerStub();

        validateSelfHosted(services, logger);

        assertTrue(logger.entries.contains(warning), logger.entries.toString());
    }

    private static List<String> unsupportedOptions(GgufEmbedderConfig.Builder config) {
        return GgufEmbedderValidator.unsupportedOptions(config.build());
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
