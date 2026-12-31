// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.triton;

import ai.vespa.embedding.GgufEmbedder;
import ai.vespa.embedding.config.GgufEmbedderConfig;
import ai.vespa.llm.clients.TritonConfig;
import ai.vespa.modelintegration.evaluator.OnnxEvaluatorOptions;
import ai.vespa.modelintegration.llamacpp.EmbeddedLlamacppRuntime;
import ai.vespa.modelintegration.llamacpp.LlamacppOptions;
import com.yahoo.config.ModelReference;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.process.InvalidInputException;
import com.yahoo.tensor.TensorType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests TritonLlamacppRuntime against a Triton image with a llama.cpp backend, given with
 * -DVESPA_USE_TRITON=true -DVESPA_TRITON_IMAGE=<image with llamacpp in its name>
 *
 * @author ingridhabrekke
 * @author glebashnik
 */
@EnabledIfSystemProperty(named = "VESPA_USE_TRITON", matches = "true")
@ExtendWith(ContainerEnvironmentAvailableCondition.class)
class TritonLlamacppRuntimeTest {

    private static final String GGUF_MODEL_PATH = "src/test/models/llm/tinyllm.gguf";
    private static final String ONNX_MODEL_PATH = "src/test/models/onnx/transformer/dummy_transformer.onnx";

    // Each test uses its own seed, and thereby model name: under Podman on macOS, Triton may not see a model
    // directory that is deleted and created again with the same name.
    // The test model has no pooling by default, but Triton's OpenAI embeddings endpoint requires pooling,
    // so the options set MEAN.
    private static LlamacppOptions options(int seed) {
        return new LlamacppOptions(1, 0, -1, -1, -1, Optional.of(LlamacppOptions.Pooling.MEAN), seed, 0, 0, false);
    }

    private static TritonServerContainer tritonContainer;

    @BeforeAll
    static void setupTritonContainer() throws IOException {
        assumeTrue(TritonServerContainer.isLlamacppImageConfigured(), "Needs a Triton image with llama.cpp");
        tritonContainer = TritonServerContainer.withLlamacpp();
        tritonContainer.start();
    }

    @AfterAll
    static void stopTritonContainer() {
        if (tritonContainer != null) tritonContainer.stop();
    }

    @Test
    void embeds_and_tokenizes_with_the_model_in_triton() {
        var runtime = new TritonLlamacppRuntime(config());
        try (var evaluator = runtime.evaluatorOf(GGUF_MODEL_PATH, options(1))) {
            var embedding = evaluator.embed("This is a test", Optional.empty());
            assertEquals(64, embedding.length);
            assertEquals(1.0, norm(embedding), 1e-4);

            // Detokenized text may differ in leading whitespace, depending on the tokenizer.
            var tokens = evaluator.tokenize("This is a test", Optional.empty());
            assertTrue(tokens.length > 0);
            assertEquals("This is a test", evaluator.detokenize(tokens, Optional.empty()).strip());
        } finally {
            runtime.deconstruct();
        }
    }

    // The llama.cpp versions in Triton and in the Java bindings may differ, which changes the values slightly.
    @Test
    void embeds_like_the_embedded_runtime() {
        var text = "This is a test";
        var runtime = new TritonLlamacppRuntime(config());
        try (var inTriton = runtime.evaluatorOf(GGUF_MODEL_PATH, options(5));
             var embedded = new EmbeddedLlamacppRuntime().evaluatorOf(GGUF_MODEL_PATH, options(5))) {
            var tritonEmbedding = inTriton.embed(text, Optional.empty());
            var embeddedEmbedding = embedded.embed(text, Optional.empty());
            assertEquals(norm(embeddedEmbedding), norm(tritonEmbedding), 1e-4);
            assertTrue(cosine(embeddedEmbedding, tritonEmbedding) > 0.99,
                       "Cosine similarity " + cosine(embeddedEmbedding, tritonEmbedding));
        } finally {
            runtime.deconstruct();
        }
    }

    @Test
    void mean_of_the_token_embeddings_is_the_mean_pooled_embedding() {
        var text = "This is a test";
        var noPooling = new LlamacppOptions(1, 0, -1, -1, -1, Optional.of(LlamacppOptions.Pooling.NONE), 7, 0, 0, false);
        var runtime = new TritonLlamacppRuntime(config());
        try (var pooled = runtime.evaluatorOf(GGUF_MODEL_PATH, options(7));
             var unpooled = runtime.evaluatorOf(GGUF_MODEL_PATH, noPooling)) {
            var tokenEmbeddings = unpooled.embedTokens(text, Optional.empty());
            assertTrue(tokenEmbeddings.length >= unpooled.tokenize(text, Optional.empty()).length);

            var mean = new float[64];
            for (var embedding : tokenEmbeddings)
                for (int i = 0; i < mean.length; i++)
                    mean[i] += embedding[i] / tokenEmbeddings.length;
            assertEquals(1.0, cosine(mean, pooled.embed(text, Optional.empty())), 1e-4);

            // Without pooling, llama-server has no single embedding of the text
            assertThrows(InvalidInputException.class, () -> unpooled.embed(text, Optional.empty()));
        } finally {
            runtime.deconstruct();
        }
    }

    @Test
    void input_longer_than_the_context_is_invalid_input() {
        var runtime = new TritonLlamacppRuntime(config());
        try (var evaluator = runtime.evaluatorOf(GGUF_MODEL_PATH, options(2))) {
            assertThrows(InvalidInputException.class, () -> evaluator.embed("This is a test. ".repeat(1000), Optional.empty()));
        } finally {
            runtime.deconstruct();
        }
    }

    @Test
    void embeds_with_a_model_whose_file_name_is_long(@TempDir Path directory) throws IOException {
        var modelPath = directory.resolve("an-embedding-model-with-a-file-name-much-longer-than-most-".repeat(2) + "q8_0.gguf");
        Files.copy(Path.of(GGUF_MODEL_PATH), modelPath);
        var runtime = new TritonLlamacppRuntime(config());
        try (var evaluator = runtime.evaluatorOf(modelPath.toString(), options(6))) {
            assertEquals(64, evaluator.embed("This is a test", Optional.empty()).length);
        } finally {
            runtime.deconstruct();
        }
    }

    @Test
    void model_is_unloaded_and_its_files_deleted_when_the_last_evaluator_closes() {
        var runtime = new TritonLlamacppRuntime(config());
        var client = new TritonModelRepositoryClient(config());
        try {
            var modelName = TritonLlamacppRuntime.generateModelName(GGUF_MODEL_PATH, options(3));
            var modelDir = tritonContainer.getModelRepositoryPath().resolve(modelName);
            var first = runtime.evaluatorOf(GGUF_MODEL_PATH, options(3));
            var second = runtime.evaluatorOf(GGUF_MODEL_PATH, options(3));
            assertTrue(client.isModelReady(modelName));
            assertTrue(Files.isRegularFile(modelDir.resolve("1/model.gguf")));

            first.close();
            assertTrue(client.isModelReady(modelName));

            second.close();
            assertFalse(client.isModelReady(modelName));
            assertFalse(Files.exists(modelDir));
        } finally {
            runtime.deconstruct();
            client.close();
        }
    }

    @Test
    void each_runtime_cleans_up_only_its_own_leftovers() throws IOException {
        var client = new TritonModelRepositoryClient(config());
        var llamacppModel = TritonLlamacppRuntime.generateModelName(GGUF_MODEL_PATH, options(4));
        // Runtimes of a previous process, which leave their models loaded.
        var previousLlamacppRuntime = new TritonLlamacppRuntime(config());
        var previousOnnxRuntime = new TritonOnnxRuntime(config());
        previousLlamacppRuntime.evaluatorOf(GGUF_MODEL_PATH, options(4));
        previousOnnxRuntime.evaluatorOf(ONNX_MODEL_PATH, new OnnxEvaluatorOptions.Builder(8).build());
        try {
            assertTrue(client.isModelReady(llamacppModel));
            assertEquals(List.of(llamacppModel), loadedModelsOf(client, true));
            assertEquals(1, loadedModelsOf(client, false).size());

            // An ONNX runtime starting up removes the leftover ONNX model, and keeps the llama.cpp model.
            new TritonOnnxRuntime(config()).deconstruct();
            assertEquals(List.of(llamacppModel), loadedModelsOf(client, true));
            assertEquals(List.of(), loadedModelsOf(client, false));

            // A llama.cpp runtime starting up removes the leftover llama.cpp model, and keeps an ONNX model.
            previousOnnxRuntime.evaluatorOf(ONNX_MODEL_PATH, new OnnxEvaluatorOptions.Builder(8).setExecutionMode(OnnxEvaluatorOptions.ExecutionMode.PARALLEL).build());
            new TritonLlamacppRuntime(config()).deconstruct();
            assertFalse(client.isModelReady(llamacppModel));
            assertEquals(List.of(), loadedModelsOf(client, true));
            assertEquals(1, loadedModelsOf(client, false).size());
        } finally {
            new TritonOnnxRuntime(config()).deconstruct(); // Removes the ONNX model
            client.close();
        }
    }

    @Test
    void embeds_the_text_inside_the_chat_template_of_the_model() {
        // tinyllm.gguf has no chat template, so llama-server applies ChatML
        var chatTemplate = embedderConfig(7).applyChatTemplate(true).systemPromptQuery("Find.").build();
        var chatml = embedderConfig(7).promptTemplateQuery("<|im_start|>system\nFind.<|im_end|>\n" +
                                                           "<|im_start|>user\n{text}<|im_end|>\n" +
                                                           "<|im_start|>assistant\n").build();
        var tensorType = TensorType.fromSpec("tensor<float>(x[64])");
        var runtime = new TritonLlamacppRuntime(config());

        try {
            var embedders = List.of(new GgufEmbedder(chatTemplate, ModelReference::value, runtime),
                                    new GgufEmbedder(chatml, ModelReference::value, runtime),
                                    new GgufEmbedder(embedderConfig(7).build(), ModelReference::value, runtime));
            // A new context for each embedding, since a context caches embeddings by prompt
            var embeddings = embedders.stream().map(embedder -> embedder.embed("red sofa", new Embedder.Context("query(q)"), tensorType))
                                      .toList();

            assertEquals(embeddings.get(1), embeddings.get(0));
            assertNotEquals(embeddings.get(2), embeddings.get(0));
        } finally {
            runtime.deconstruct(); // Unloads every model of the runtime, also when an embedder fails to construct
        }
    }

    private static GgufEmbedderConfig.Builder embedderConfig(int seed) {
        return new GgufEmbedderConfig.Builder().embeddingModel(ModelReference.valueOf(GGUF_MODEL_PATH)).seed(seed)
                                               .poolingType(GgufEmbedderConfig.PoolingType.Enum.MEAN);
    }

    // The models in the repository that Triton has ready, of llama.cpp or other backends.
    private static List<String> loadedModelsOf(TritonModelRepositoryClient client, boolean llamacpp) throws IOException {
        try (var dirs = Files.list(tritonContainer.getModelRepositoryPath())) {
            return dirs.filter(dir -> TritonLlamacppRuntime.isLlamacppModel(dir) == llamacpp)
                       .map(dir -> dir.getFileName().toString())
                       .filter(client::isModelReady)
                       .toList();
        }
    }

    private static double norm(float[] vector) {
        double sum = 0;
        for (float value : vector) sum += value * value;
        return Math.sqrt(sum);
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0;
        for (int i = 0; i < a.length; i++) dot += a[i] * b[i];
        return dot / (norm(a) * norm(b));
    }

    private static TritonConfig config() {
        return new TritonConfig.Builder()
                .target(tritonContainer.getGrpcEndpoint())
                .llamacppEndpoint(tritonContainer.getLlamacppEndpoint())
                .modelControlMode(TritonConfig.ModelControlMode.EXPLICIT)
                .modelRepositoryPath(tritonContainer.getModelRepositoryPath().toString())
                .build();
    }

}
