// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.xml;

import ai.vespa.rankingexpression.importer.onnx.OnnxImporter;
import com.yahoo.config.model.ApplicationPackageTester;
import com.yahoo.config.model.api.ApplicationClusterEndpoint;
import com.yahoo.config.model.api.ContainerEndpoint;
import com.yahoo.config.model.api.MlModelSizeProvider;
import com.yahoo.config.model.api.OnnxModelCost;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.config.model.deploy.TestProperties;
import com.yahoo.config.model.provision.InMemoryProvisioner;
import com.yahoo.config.provision.Environment;
import com.yahoo.config.provision.NodeResources;
import com.yahoo.config.provision.RegionName;
import com.yahoo.config.provision.SystemName;
import com.yahoo.config.provision.Zone;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;
import com.yahoo.vespa.model.container.ml.MlModelSpec;
import com.yahoo.vespa.model.container.ml.GgufMetadata;
import com.yahoo.vespa.model.container.ml.GgufWriter;
import com.yahoo.vespa.model.container.ml.MockMlModelSizeProvider;
import com.yahoo.vespa.model.ml.ImportedModelTester;
import com.yahoo.yolean.Exceptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the estimated inference memory of the machine learning models of a container cluster, and its effect on the heap.
 *
 * @author glebashnik
 */
public class InferenceMemoryEstimateTest {

    private static final long GIB = 1024L * 1024 * 1024;
    private static final NodeResources RESOURCES = new NodeResources(4, 16, 125, 1);

    private static final long MIB = 1024L * 1024;

    // The estimate of the compute buffers of a GGUF model in llama.cpp.
    private static final long COMPUTE_BUFFERS = 128 * MIB;

    // 1000 key and value elements per token take 2000 bytes of KV cache per token in f16.
    // A vocabulary of 100 tokens takes 400 bytes of logits per token.
    private static final GgufMetadata QWEN3_METADATA = new GgufMetadata("qwen3", 1024, 1000, 100);
    private static final byte[] QWEN3_GGUF = GgufWriter.bytesOf(QWEN3_METADATA);

    private static final String CONTAINER_SERVICES = """
            <services version="1.0">
              <container id="container" version="1.0">
                %s
                <nodes count="2">
                  <resources vcpu="4" memory="16Gb" disk="125Gb"/>
                </nodes>
              </container>
            </services>
            """;

    private static final Path ONNX_TEST_APP = Path.of("src/test/cfg/application/onnx");

    private static final String GLOBAL_PHASE_SERVICES = """
            <services version="1.0">
              <container id="container" version="1.0">
                <search/>
                <nodes count="2">
                  <resources vcpu="4" memory="16Gb" disk="125Gb"/>
                </nodes>
              </container>
              <content id="test" version="1.0">
                <redundancy>1</redundancy>
                <documents>
                  <document mode="index" type="test"/>
                </documents>
                <nodes count="2">
                  <resources vcpu="4" memory="16Gb" disk="125Gb"/>
                </nodes>
              </content>
            </services>
            """;

    private static final String GLOBAL_PHASE_SCHEMA = """
            schema test {
                document test {
                    field document_value type tensor<float>(d0[1]) {
                        indexing: attribute
                    }
                }
                onnx-model my_add {
                    file: files/add.onnx
                    input input1: query(q1)
                    input input2: query(q2)
                    output output: out
                }
                rank-profile global_ranker {
                    inputs {
                        query(q1) tensor<float>(d0[1])
                        query(q2) tensor<float>(d0[1])
                    }
                    first-phase {
                        expression: 1
                    }
                    global-phase {
                        expression: sum(onnx(my_add).out)
                    }
                }
            }
            """;

    private static final String ONNX_ENCODER_DECODER = """
            <component id="generator" class="ai.vespa.llm.clients.OnnxEncoderDecoder">
              <config name="ai.vespa.llm.generation.onnx-encoder-decoder">
                <tokenizerModel url="https://example.invalid/tokenizer.model"/>
                <encoderModel url="https://example.invalid/encoder.onnx"/>
                <decoderModel url="https://example.invalid/decoder.onnx"/>
              </config>
            </component>
            """;

    private static final String ONNX_ENCODER_DECODER_WITH_DASHED_NAMES = """
            <component id="generator" class="ai.vespa.llm.clients.OnnxEncoderDecoder">
              <config name="ai.vespa.llm.generation.onnx-encoder-decoder">
                <tokenizer-model url="https://example.invalid/tokenizer.model"/>
                <encoder-model url="https://example.invalid/encoder.onnx"/>
                <decoder-model url="https://example.invalid/decoder.onnx"/>
              </config>
            </component>
            """;

    private static final String ONNX_EMBEDDER = """
            <component id="%s" type="hugging-face-embedder">
              <transformer-model %s/>
              <tokenizer-model path="files/tokenizer.json"/>
            </component>
            """;

    @Test
    void gguf_embedder_in_triton_estimates_its_model_and_projector(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model path="models/model.gguf"/>
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                """);
        write(appDir.resolve("models/model.gguf"), "x".repeat(1000));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(1000 + COMPUTE_BUFFERS + 2000, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_inside_the_container_estimates_its_model_only(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model path="models/model.gguf"/>
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                """);
        write(appDir.resolve("models/model.gguf"), "x".repeat(1000));

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(1000 + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_in_triton_uses_a_default_size_when_the_size_of_its_projector_is_unknown(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model path="models/model.gguf"/>
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                """);
        write(appDir.resolve("models/model.gguf"), "x".repeat(1000));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.empty()));

        assertTrue(usesDefaultFileSize(cluster));
    }

    @Test
    void gguf_embedder_inside_the_container_does_not_count_its_projector_of_unknown_size(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model path="models/model.gguf"/>
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                """);
        write(appDir.resolve("models/model.gguf"), "x".repeat(1000));

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.empty()));

        assertFalse(usesDefaultFileSize(cluster));
    }

    @Test
    void gguf_embedder_with_a_model_of_unknown_size_is_estimated_as_a_model_of_300_mib(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model url="https://example.invalid/model.gguf"/>
                """);

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.empty()));

        assertEquals(300 * MIB + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void models_are_not_counted_without_a_size_provider(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model url="https://example.invalid/model.gguf"/>
                """);

        var cluster = build(appDir, properties(false), Optional.empty(), OnnxModelCost.disabled());

        assertEquals(0, cluster.estimatedInferenceMemoryInBytes());
        assertEquals(List.of(), registeredModelIds(cluster));
    }

    @Test
    void gguf_embedder_with_a_model_of_size_0_is_estimated_as_a_model_of_300_mib(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model url="https://example.invalid/model.gguf"/>
                """);

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(0)));

        assertEquals(300 * MIB + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
        assertTrue(usesDefaultFileSize(cluster));
    }

    @Test
    void gguf_model_is_not_estimated_when_the_flag_is_off(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model url="https://example.invalid/model.gguf"/>
                """);

        var cluster = build(appDir, properties(true).setUseMlModelRegistry(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(List.of(), registeredModelIds(cluster));
        assertEquals(0, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_with_a_model_id_is_estimated_from_the_size_of_the_file_at_the_url_of_the_model_id(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model model-id="llama-3.2-1b"/>
                """);
        var lookedUp = new ArrayList<URI>();

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> { lookedUp.add(uri); return OptionalLong.of(2000); }));

        assertEquals(2000 + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
        assertEquals(List.of(URI.create("https://data.vespa-cloud.com/gguf_models/llama-3.2-1b-instruct-q8_0.gguf")), lookedUp);
    }

    @Test
    void gguf_embedder_with_a_model_id_and_a_path_is_estimated_from_the_file_at_the_url_of_the_model_id(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model model-id="llama-3.2-1b" path="models/model.gguf"/>
                """);
        write(appDir.resolve("models/model.gguf"), "x".repeat(1000));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(2000 + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_with_a_url_and_a_path_is_estimated_from_the_file_at_the_url(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model url="https://example.invalid/model.gguf" path="models/model.gguf"/>
                """);
        write(appDir.resolve("models/model.gguf"), "x".repeat(1000));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(2000 + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void heap_leaves_out_the_estimated_memory_of_gguf_models(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model url="https://example.invalid/model.gguf"/>
                """);

        var withoutInferenceMemory = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(GIB)));
        var withInferenceMemory = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(5 * GIB)));

        double heapGb = withoutInferenceMemory.getMemoryPercentage().orElseThrow().asAbsoluteGb().orElseThrow();
        double heapWithModelGb = withInferenceMemory.getMemoryPercentage().orElseThrow().asAbsoluteGb().orElseThrow();
        assertEquals(4 * withInferenceMemory.heapSizePercentageOfAvailable() * 1e-2, heapGb - heapWithModelGb, 1e-9);
    }

    @Test
    void gguf_embedder_in_triton_has_the_trained_context_for_each_sequence(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", "<parallel>2</parallel>"));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(QWEN3_GGUF)));

        assertEquals(2000 + COMPUTE_BUFFERS + 1024 * 2 * 2000, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_in_triton_rounds_up_the_context_of_each_sequence(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", "<parallel>4</parallel><context-size>512</context-size>"));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(QWEN3_GGUF)));

        // Each of the 4 sequences gets 512 / 4 = 128 tokens, which llama.cpp rounds up to 256.
        assertEquals(2000 + COMPUTE_BUFFERS + 4 * 256 * 2000, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_in_triton_has_a_kv_cache_of_its_context_size(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", "<parallel>2</parallel><context-size>512</context-size>"));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(QWEN3_GGUF)));

        assertEquals(2000 + COMPUTE_BUFFERS + 512 * 2000, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_in_triton_has_the_logits_of_a_batch_twice_only_for_token_embeddings(@TempDir Path appDir) {
        long withoutLogits = 2000 + COMPUTE_BUFFERS + 1024 * 2000;
        var logits = Map.of("", 0L,
                            "<pooling-strategy>mean</pooling-strategy>", 0L,
                            "<pooling-strategy>none</pooling-strategy>", 2 * 512 * 400L,
                            "<pooling-strategy>none</pooling-strategy><physical-max-batch-size>768</physical-max-batch-size>", 2 * 768 * 400L,
                            "<pooling-strategy>none</pooling-strategy><logical-max-batch-size>256</logical-max-batch-size>", 2 * 256 * 400L,
                            // The context has 1024 tokens
                            "<pooling-strategy>none</pooling-strategy><physical-max-batch-size>2048</physical-max-batch-size>", 2 * 1024 * 400L);

        logits.forEach((options, expected) -> {
            writeComponents(appDir, ggufEmbedder("embedder", options));
            var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(QWEN3_GGUF)));
            assertEquals(withoutLogits + expected, cluster.estimatedInferenceMemoryInBytes(), options);
        });
    }

    @Test
    void gguf_embedder_in_jllama_shares_the_trained_context(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", "<parallel>2</parallel>"));

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(QWEN3_GGUF)));

        assertEquals(2000 + COMPUTE_BUFFERS + 1024 * 2000 + (1024 + 512) * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_in_jllama_has_logits_of_a_logical_and_a_physical_batch(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", "<physical-max-batch-size>256</physical-max-batch-size>"));

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(QWEN3_GGUF)));

        assertEquals(2000 + COMPUTE_BUFFERS + 1024 * 2000 + (1024 + 256) * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_in_jllama_has_the_logits_of_its_logical_batch_size(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", "<logical-max-batch-size>256</logical-max-batch-size>"));

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(QWEN3_GGUF)));

        assertEquals(2000 + COMPUTE_BUFFERS + 1024 * 2000 + (256 + 256) * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_in_jllama_has_the_logits_of_at_most_its_context_size(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", "<context-size>128</context-size>"));

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(QWEN3_GGUF)));

        // llama.cpp limits the batches to the context of 128 tokens.
        // Then it rounds the context of the KV cache up to 256 tokens.
        assertEquals(2000 + COMPUTE_BUFFERS + 256 * 2000 + (128 + 128) * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_architecture_without_a_kv_cache_has_no_kv_cache_or_logits(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", ""));
        var metadata = new GgufMetadata("nomic-bert", 2048, 18432, 30522);

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(GgufWriter.bytesOf(metadata))));

        assertEquals(2000 + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_gets_the_metadata_of_its_model_and_not_of_its_projector(@TempDir Path appDir) {
        writeServices(appDir, """
                <transformer-model url="https://example.invalid/model.gguf"/>
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                """);
        var lookedUp = new ArrayList<URI>();

        build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> { lookedUp.add(uri); return Optional.empty(); }));

        assertEquals(List.of(URI.create("https://example.invalid/model.gguf")), lookedUp);
    }

    @Test
    void gguf_embedder_with_a_package_model_uses_its_metadata(@TempDir Path appDir) throws IOException {
        writeServices(appDir, """
                <transformer-model path="models/model.gguf"/>
                """);
        var file = appDir.resolve("models/model.gguf");
        Files.createDirectories(file.getParent());
        // The model has 2 layers with 4 heads of 16 key and 16 value elements.
        // That gives 2 * 4 * (16 + 16) elements per token.
        Files.write(file, new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.context_length", 4096)
                .uint32("llama.block_count", 2)
                .uint32("llama.embedding_length", 64)
                .uint32("llama.attention.head_count", 4)
                .end()
                .bytes());

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.empty()));

        assertEquals(Files.size(file) + COMPUTE_BUFFERS + 4096 * 2 * 4 * (16 + 16) * 2, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void onnx_model_is_estimated_by_the_ml_model_registry_when_the_flag_is_on(@TempDir Path appDir) {
        writeOnnxEmbedders(appDir, "url=\"https://example.invalid/model.onnx\"");

        var cluster = build(appDir, properties(false).setUseMlModelRegistry(true),
                            new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)));

        assertEquals(1000 * MIB, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_embedder_looks_up_no_metadata_when_the_flag_is_off(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder", ""));
        var lookups = new AtomicInteger();
        var sizeProvider = new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> {
            lookups.incrementAndGet();
            return Optional.of(QWEN3_GGUF);
        });

        build(appDir, properties(false).setUseMlModelRegistry(false), sizeProvider);

        assertEquals(0, lookups.get());
    }

    @Test
    void onnx_model_is_left_to_onnx_model_cost_when_the_flag_is_off(@TempDir Path appDir) {
        writeOnnxEmbedders(appDir, "url=\"https://example.invalid/model.onnx\"");

        var cluster = build(appDir, properties(false).setUseMlModelRegistry(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)));

        assertEquals(0, cluster.estimatedInferenceMemoryInBytes());
        assertEquals(List.of(), cluster.mlModelRegistry().specsOfLoadedCopies());
    }

    @Test
    void onnx_model_cost_is_not_counted_when_the_flag_is_on(@TempDir Path appDir) {
        writeOnnxEmbedders(appDir, "url=\"https://example.invalid/model.onnx\"");
        var onnxModelCost = new ImportedModelTester.MockCalculator() {
            @Override public long aggregatedModelCostInBytes() { return 5 * GIB; }
        };

        var cluster = build(appDir, properties(false).setUseMlModelRegistry(true),
                            new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)), (pkg, app, clusterId) -> onnxModelCost);

        assertEquals(1000 * MIB, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void onnx_model_in_triton_is_scaled_by_the_triton_factor(@TempDir Path appDir) {
        writeOnnxEmbedders(appDir, "url=\"https://example.invalid/model.onnx\"");

        var cluster = build(appDir, properties(true).setTritonOnnxModelCostFactor(1.5),
                            new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)));

        assertEquals(1500 * MIB, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void onnx_model_with_memory_stats_is_estimated_from_its_peak_memory(@TempDir Path appDir) {
        writeOnnxEmbedders(appDir, "path=\"files/model.onnx\"");
        write(appDir.resolve("files/model.onnx"), "x".repeat(1000));
        write(appDir.resolve("models.generated/replicated/files_model_onnx.memory_stats"),
              "{\"vm_size\": 1000000000, \"vm_rss\": 500000000}");

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.empty()));

        assertEquals(1100000000, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void onnx_model_of_two_embedders_is_counted_once(@TempDir Path appDir) {
        writeOnnxEmbedders(appDir, "url=\"https://example.invalid/model.onnx\"", "url=\"https://example.invalid/model.onnx\"");

        var cluster = build(appDir, properties(false),
                            new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)));

        assertEquals(1000 * MIB, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void onnx_model_of_two_embedders_with_different_options_is_counted_twice(@TempDir Path appDir) {
        writeComponents(appDir, """
                <component id="embedder0" type="hugging-face-embedder">
                  <transformer-model url="https://example.invalid/model.onnx"/>
                  <tokenizer-model path="files/tokenizer.json"/>
                  <onnx-execution-mode>sequential</onnx-execution-mode>
                </component>
                <component id="embedder1" type="hugging-face-embedder">
                  <transformer-model url="https://example.invalid/model.onnx"/>
                  <tokenizer-model path="files/tokenizer.json"/>
                  <onnx-execution-mode>parallel</onnx-execution-mode>
                </component>
                """);
        write(appDir.resolve("files/tokenizer.json"), "{}");

        var cluster = build(appDir, properties(false),
                            new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)));

        assertEquals(2000 * MIB, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_model_of_two_embedders_inside_the_container_is_counted_twice(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder0", "") + ggufEmbedder("embedder1", ""));

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(2 * (2000 + COMPUTE_BUFFERS), cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_model_of_two_embedders_in_triton_with_the_same_options_is_counted_once(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder0", "") + ggufEmbedder("embedder1", ""));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(2000 + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
    }

    // {@code TritonLlamacppRuntime} leaves {@code normalize} out of the name of the model in Triton.
    @Test
    void gguf_embedders_in_triton_differing_only_in_normalize_share_a_copy(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder0", "<normalize>true</normalize>") +
                                ggufEmbedder("embedder1", "<normalize>false</normalize>"));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(2000 + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void gguf_model_of_two_embedders_in_triton_with_different_options_is_counted_twice(@TempDir Path appDir) {
        writeComponents(appDir, ggufEmbedder("embedder0", "<context-size>512</context-size>") +
                                ggufEmbedder("embedder1", "<context-size>1024</context-size>"));

        var cluster = build(appDir, true, new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(2 * (2000 + COMPUTE_BUFFERS), cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void onnx_model_of_model_evaluation_is_registered(@TempDir Path appDir) throws IOException {
        writeComponents(appDir, "<model-evaluation/>");
        Files.createDirectories(appDir.resolve("models"));
        Files.copy(ONNX_TEST_APP.resolve("models/mul.onnx"), appDir.resolve("models/mul.onnx"));

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.empty()));

        assertEquals(List.of("models/mul.onnx"), registeredModelIds(cluster));
    }

    @Test
    void onnx_model_of_global_phase_ranking_is_registered(@TempDir Path appDir) throws IOException {
        write(appDir.resolve("services.xml"), GLOBAL_PHASE_SERVICES);
        write(appDir.resolve("schemas/test.sd"), GLOBAL_PHASE_SCHEMA);
        Files.createDirectories(appDir.resolve("files"));
        Files.copy(ONNX_TEST_APP.resolve("files/add.onnx"), appDir.resolve("files/add.onnx"));

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.empty()));

        assertEquals(List.of("files/add.onnx"), registeredModelIds(cluster));
    }

    @Test
    void local_llm_model_is_estimated_from_its_file_size(@TempDir Path appDir) {
        writeComponents(appDir, """
                <component id="llm" class="ai.vespa.llm.clients.LocalLLM">
                  <config name="ai.vespa.llm.clients.llm-local-client">
                    <model url="https://example.invalid/llm.gguf"/>
                  </config>
                </component>
                """);

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(2000 + COMPUTE_BUFFERS, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void local_llm_has_a_kv_cache_of_its_default_context_size(@TempDir Path appDir) {
        writeComponents(appDir, localLlm("llm"));
        var metadata = new GgufMetadata("llama", 131072, 1000, 100);

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(GgufWriter.bytesOf(metadata))));

        assertEquals(2000 + COMPUTE_BUFFERS + 4096 * 2000 + 512 * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void local_llm_reads_a_config_with_dashed_names_and_unknown_fields(@TempDir Path appDir) {
        writeComponents(appDir, """
                <component id="llm" class="ai.vespa.llm.clients.LocalLLM">
                  <config name="ai.vespa.llm.clients.llm-local-client">
                    <model url="https://example.invalid/llm.gguf"/>
                    <context-size>2048</context-size>
                    <unknownField>1</unknownField>
                  </config>
                </component>
                """);
        var metadata = new GgufMetadata("llama", 131072, 1000, 100);

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(GgufWriter.bytesOf(metadata))));

        assertEquals(2000 + COMPUTE_BUFFERS + 2048 * 2000 + 512 * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void local_llm_with_an_invalid_config_value_fails_the_deployment(@TempDir Path appDir) {
        writeComponents(appDir, """
                <component id="llm" class="ai.vespa.llm.clients.LocalLLM">
                  <config name="ai.vespa.llm.clients.llm-local-client">
                    <model url="https://example.invalid/llm.gguf"/>
                    <maxTokens>abc</maxTokens>
                  </config>
                </component>
                """);

        var e = assertThrows(RuntimeException.class, () -> build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000))));

        assertEquals("Invalid config 'ai.vespa.llm.clients.llm-local-client' of component 'llm': For input string: \"abc\"", Exceptions.toMessageString(e));
    }

    @Test
    void local_llm_rounds_up_the_context_of_each_parallel_request(@TempDir Path appDir) {
        writeComponents(appDir, """
                <component id="llm" class="ai.vespa.llm.clients.LocalLLM">
                  <config name="ai.vespa.llm.clients.llm-local-client">
                    <model url="https://example.invalid/llm.gguf"/>
                    <parallelRequests>3</parallelRequests>
                  </config>
                </component>
                """);
        var metadata = new GgufMetadata("llama", 131072, 1000, 100);

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(GgufWriter.bytesOf(metadata))));

        // Each of the 3 requests gets 4096 / 3 = 1365 tokens of the default context.
        // llama.cpp rounds 1365 up to 1536.
        assertEquals(2000 + COMPUTE_BUFFERS + 3 * 1536 * 2000 + 512 * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void local_llm_model_has_a_kv_cache_of_its_context_size(@TempDir Path appDir) {
        writeComponents(appDir, """
                <component id="llm" class="ai.vespa.llm.clients.LocalLLM">
                  <config name="ai.vespa.llm.clients.llm-local-client">
                    <model url="https://example.invalid/llm.gguf"/>
                    <contextSize>2048</contextSize>
                  </config>
                </component>
                """);
        var metadata = new GgufMetadata("llama", 131072, 1000, 100);

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(GgufWriter.bytesOf(metadata))));

        assertEquals(2000 + COMPUTE_BUFFERS + 2048 * 2000 + 512 * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void local_llm_without_attention_heads_has_no_kv_cache(@TempDir Path appDir) {
        writeComponents(appDir, localLlm("llm"));
        var metadata = new GgufMetadata("mamba", 1048576, 0, 100);

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> Optional.of(GgufWriter.bytesOf(metadata))));

        assertEquals(2000 + COMPUTE_BUFFERS + 512 * 400, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void local_llm_model_is_not_estimated_when_the_flag_is_off(@TempDir Path appDir) {
        writeComponents(appDir, localLlm("llm"));

        var cluster = build(appDir, properties(false).setUseMlModelRegistry(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(List.of(), registeredModelIds(cluster));
        assertEquals(0, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void local_llm_model_of_two_components_is_counted_twice(@TempDir Path appDir) {
        writeComponents(appDir, localLlm("llm0") + localLlm("llm1"));

        var cluster = build(appDir, properties(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(2000)));

        assertEquals(2 * (2000 + COMPUTE_BUFFERS), cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void onnx_encoder_decoder_models_are_estimated_when_the_flag_is_on(@TempDir Path appDir) {
        writeComponents(appDir, ONNX_ENCODER_DECODER);

        var cluster = build(appDir, properties(false).setUseMlModelRegistry(true),
                            new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)));

        assertEquals(List.of("https://example.invalid/encoder.onnx", "https://example.invalid/decoder.onnx"), registeredModelIds(cluster));
        assertEquals(2000 * MIB, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void onnx_encoder_decoder_models_with_dashed_config_names_are_estimated(@TempDir Path appDir) {
        writeComponents(appDir, ONNX_ENCODER_DECODER_WITH_DASHED_NAMES);

        var cluster = build(appDir, false, new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)));

        assertEquals(List.of("https://example.invalid/encoder.onnx", "https://example.invalid/decoder.onnx"), registeredModelIds(cluster));
        assertEquals(2000 * MIB, cluster.estimatedInferenceMemoryInBytes());
    }

    @Test
    void local_llm_looks_up_no_metadata_when_the_flag_is_off(@TempDir Path appDir) {
        writeComponents(appDir, localLlm("llm"));
        var lookups = new AtomicInteger();
        var sizeProvider = new MockMlModelSizeProvider(uri -> OptionalLong.of(2000), uri -> {
            lookups.incrementAndGet();
            return Optional.of(QWEN3_GGUF);
        });

        build(appDir, properties(false).setUseMlModelRegistry(false), sizeProvider);

        assertEquals(0, lookups.get());
    }

    @Test
    void onnx_encoder_decoder_models_are_not_estimated_when_the_flag_is_off(@TempDir Path appDir) {
        writeComponents(appDir, ONNX_ENCODER_DECODER);
        var onnxModelCost = new ImportedModelTester.MockCalculator();

        var cluster = build(appDir, properties(false).setUseMlModelRegistry(false), new MockMlModelSizeProvider(uri -> OptionalLong.of(500 * MIB)),
                            (pkg, app, clusterId) -> onnxModelCost);

        assertEquals(List.of(), registeredModelIds(cluster));
        assertEquals(Map.of(), onnxModelCost.models());
    }

    private static TestProperties properties(boolean useTriton) {
        return new TestProperties().setHostedVespa(true).setMultitenant(true).setUseTriton(useTriton).setUseMlModelRegistry(true);
    }

    private static ApplicationContainerCluster build(Path appDir, boolean useTriton, MlModelSizeProvider sizeProvider) {
        return build(appDir, properties(useTriton), sizeProvider);
    }

    private static ApplicationContainerCluster build(Path appDir, TestProperties properties, MlModelSizeProvider sizeProvider) {
        return build(appDir, properties, sizeProvider, OnnxModelCost.disabled());
    }

    private static ApplicationContainerCluster build(Path appDir, TestProperties properties, MlModelSizeProvider sizeProvider,
                                                     OnnxModelCost onnxModelCost) {
        return build(appDir, properties, Optional.of(sizeProvider), onnxModelCost);
    }

    private static ApplicationContainerCluster build(Path appDir, TestProperties properties, Optional<MlModelSizeProvider> sizeProvider,
                                                     OnnxModelCost onnxModelCost) {
        var builder = new DeployState.Builder()
                .applicationPackage(ApplicationPackageTester.create(appDir.toString()).app())
                .zone(new Zone(SystemName.PublicCd, Environment.prod, RegionName.from("us-east-1")))
                .properties(properties)
                .modelHostProvisioner(new InMemoryProvisioner(8, RESOURCES, false))
                .endpoints(Set.of(new ContainerEndpoint("container", ApplicationClusterEndpoint.Scope.zone, List.of("container.example.invalid"))))
                .sidecarProvider((clusterId, minNodeResources, needTriton) -> List.of())
                .onnxModelCost(onnxModelCost)
                .modelImporters(List.of(new OnnxImporter()));
        sizeProvider.ifPresent(builder::mlModelSizeProvider);

        try {
            return new VespaModel(builder.build()).getContainerClusters().get("container");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static List<String> registeredModelIds(ApplicationContainerCluster cluster) {
        return cluster.mlModelRegistry().specsOfLoadedCopies().stream().map(MlModelSpec::redactedId).toList();
    }

    private static boolean usesDefaultFileSize(ApplicationContainerCluster cluster) {
        var registry = cluster.mlModelRegistry();
        return registry.specsOfLoadedCopies().stream().anyMatch(spec -> ! registry.filesOfUnknownSize(spec).isEmpty());
    }

    private static String ggufEmbedder(String id, String options) {
        return """
                <component id="%s" type="gguf-embedder">
                  <transformer-model url="https://example.invalid/model.gguf"/>
                  %s
                </component>
                """.formatted(id, options);
    }

    private static String localLlm(String id) {
        return """
                <component id="%s" class="ai.vespa.llm.clients.LocalLLM">
                  <config name="ai.vespa.llm.clients.llm-local-client">
                    <model url="https://example.invalid/llm.gguf"/>
                  </config>
                </component>
                """.formatted(id);
    }

    private static void writeServices(Path appDir, String embedderElements) {
        writeComponents(appDir, "<component id=\"embedder\" type=\"gguf-embedder\">" + embedderElements + "</component>");
    }

    private static void writeOnnxEmbedders(Path appDir, String... modelAttributes) {
        var components = new StringBuilder();
        for (int i = 0; i < modelAttributes.length; i++)
            components.append(ONNX_EMBEDDER.formatted("embedder" + i, modelAttributes[i]));
        writeComponents(appDir, components.toString());
        write(appDir.resolve("files/tokenizer.json"), "{}");
    }

    private static void writeComponents(Path appDir, String components) {
        write(appDir.resolve("services.xml"), CONTAINER_SERVICES.formatted(components));
    }

    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

}
