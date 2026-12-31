// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.embedding;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import ai.vespa.modelintegration.llamacpp.LlamacppEvaluator;
import ai.vespa.modelintegration.llamacpp.LlamacppOptions;
import ai.vespa.modelintegration.llamacpp.LlamacppRuntime;
import com.yahoo.config.ModelReference;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.process.InvalidInputException;
import com.yahoo.language.process.InvocationContext;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests GgufEmbedder with a fake llama.cpp runtime, i.e. what it does regardless of where the model runs.
 *
 * @author ingridhabrekke
 * @author glebashnik
 */
class GgufEmbedderRuntimeTest {

    private static final String MODEL = "models/embedder.gguf";
    private static final String MMPROJ = "models/mmproj.gguf";
    private static final Embedder.Image IMAGE = new Embedder.Image(new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1 });
    private static final TensorType TYPE = TensorType.fromSpec("tensor<float>(x[3])");

    @Test
    void config_maps_to_llamacpp_options() {
        var runtime = new FakeRuntime();
        var config = config().parallel(4).contextSize(8192).logicalMaxBatchSize(2048).physicalMaxBatchSize(1024)
                .gpuLayers(99).poolingType(GgufEmbedderConfig.PoolingType.Enum.LAST).seed(42).threads(8)
                .batchThreads(6).continuousBatching(true);
        new GgufEmbedder(config.build(), ModelReference::value, runtime).deconstruct();

        assertEquals(MODEL, runtime.modelPath);
        assertEquals(new LlamacppOptions(4, 8192, 2048, 1024, 99, Optional.of(LlamacppOptions.Pooling.LAST), 42, 8, 6, true),
                     runtime.options);
        assertTrue(runtime.evaluator.closed);
    }

    @Test
    void default_config_leaves_llamacpp_defaults() {
        var runtime = new FakeRuntime();
        new GgufEmbedder(config().build(), ModelReference::value, runtime).deconstruct();

        assertEquals(new LlamacppOptions(1, 0, -1, -1, -1, Optional.empty(), -1, 0, 0, false), runtime.options);
    }

    @Test
    void embeds_the_text_in_its_prompt_template_and_normalizes_if_configured() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(config().promptTemplateQuery("query: {text}").normalize(true).build(), ModelReference::value, runtime);
        var context = new Embedder.Context("query(q)");

        var embedding = embedder.embed("hello", context, TYPE);

        assertEquals(List.of("query: hello"), runtime.evaluator.embedded);
        assertEquals(Tensor.from(TYPE, "[0.6, 0.0, 0.8]"), embedding);
    }

    @Test
    void embedding_into_a_tensor_type_which_does_not_fit_fails_as_invalid_input() {
        var embedder = new GgufEmbedder(config().build(), ModelReference::value, new FakeRuntime());
        var context = new Embedder.Context("test");

        for (var type : List.of("tensor<float>(x[2],y[3])", "tensor<float>(x{})", "tensor<float>(x[4])")) {
            var e = assertThrows(IllegalArgumentException.class, () -> embedder.embed("text", context, TensorType.fromSpec(type)));
            assertTrue(e.getMessage().startsWith("Error in embedding to type '" + type + "'"), e.getMessage());
        }
    }

    @Test
    void embedding_into_a_smaller_tensor_type_keeps_the_first_values_and_normalizes_them() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(config().normalize(true).build(), ModelReference::value, runtime);
        var type = TensorType.fromSpec("tensor<float>(x[2])");

        var textEmbedding = embedder.embed("hello", document(), type);
        var imageEmbedding = new GgufEmbedder(withProjector().normalize(true).build(), ModelReference::value, runtime)
                .embed(Embedder.Input.of(IMAGE), document(), type);

        // The model gives [3, 0, 4], so the first two values normalize to [1, 0], not to the [0.6, 0] of all three
        assertEquals(Tensor.from(type, "[1.0, 0.0]"), textEmbedding);
        assertEquals(Tensor.from(type, "[1.0, 0.0]"), imageEmbedding);
    }

    @Test
    void embeds_each_token_into_a_mixed_tensor_type_without_pooling() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(withProjector().poolingType(GgufEmbedderConfig.PoolingType.Enum.NONE)
                                                       .promptTemplateQuery("[Q] {text}").promptTemplateDocument("[D] {image}").build(),
                                        ModelReference::value, runtime);
        var type = TensorType.fromSpec("tensor<float>(token{},x[3])");

        var query = embedder.embed("sofa", query(), type);
        var page = embedder.embed(Embedder.Input.of(IMAGE), document(), type);

        assertEquals(List.of("[Q] sofa"), runtime.evaluator.tokenEmbeddingPrompts);
        assertEquals(List.of(new ImageInput("[D] ", IMAGE, "")), runtime.evaluator.tokenEmbeddingImageInputs);
        assertEquals(Tensor.from(type, "{0:[3.0, 0.0, 4.0], 1:[0.0, -2.0, 0.0]}"), query);
        assertEquals(Tensor.from(type, "{0:[0.0, 5.0, 0.0], 1:[3.0, 0.0, -4.0], 2:[1.0, 0.0, 0.0], 3:[0.0, 0.0, 2.0], 4:[0.0, 1.0, 0.0]}"), page);
        assertEquals(List.of(), runtime.evaluator.embedded);
        assertEquals(List.of(), runtime.evaluator.imageInputs);
    }

    @Test
    void token_embeddings_keep_their_first_values_and_normalize_them() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(config().poolingType(GgufEmbedderConfig.PoolingType.Enum.NONE).normalize(true).build(),
                                        ModelReference::value, runtime);

        var all = TensorType.fromSpec("tensor<float>(token{},x[3])");
        assertEquals(Tensor.from(all, "{0:[0.6, 0.0, 0.8], 1:[0.0, -1.0, 0.0]}"), embedder.embed("sofa", document(), all));
        // The first 2 values of an embedding may all be 0
        runtime.evaluator.tokenEmbeddings = new float[][] { { 3, 0, 4 }, { 0, -2, 0 }, { 0, 0, 7 } };
        var first = TensorType.fromSpec("tensor<bfloat16>(token{},x[2])");
        assertEquals(Tensor.from(first, "{0:[1.0, 0.0], 1:[0.0, -1.0], 2:[0.0, 0.0]}"), embedder.embed("sofa", document(), first));
    }

    @Test
    void token_embeddings_of_documents_are_packed_into_the_bits_of_an_int8_type() {
        var runtime = new FakeRuntime();
        runtime.evaluator.tokenEmbeddings = new float[][] { { 1, -1, 1, -1, -1, -1, -1, 1 }, { -1, 0, 0, 0, 0, 0, 2, 0 } };
        var embedder = new GgufEmbedder(config().poolingType(GgufEmbedderConfig.PoolingType.Enum.NONE).normalize(true).build(),
                                        ModelReference::value, runtime);
        var type = TensorType.fromSpec("tensor<int8>(token{},x[1])");

        // The bits are 10100001 and 00000010, with the first value in the highest bit
        assertEquals(Tensor.from(type, "{0:[-95], 1:[2]}"), embedder.embed("sofa", document(), type));

        var e = assertThrows(IllegalArgumentException.class, () -> embedder.embed("sofa", query(), type));
        assertEquals("Error in embedding to type 'tensor<int8>(token{},x[1])': a query should have float token embeddings, " +
                     "also when the documents have packed bits.", e.getMessage());
    }

    @Test
    void token_embeddings_fill_a_type_whose_indexed_dimension_sorts_first() {
        var embedder = new GgufEmbedder(withProjector().poolingType(GgufEmbedderConfig.PoolingType.Enum.NONE).build(),
                                        ModelReference::value, new FakeRuntime());
        var type = TensorType.fromSpec("tensor<float>(patch{},embedding[3])");

        assertEquals(Tensor.from(type, "{0:[3.0, 0.0, 4.0], 1:[0.0, -2.0, 0.0]}"), embedder.embed("sofa", document(), type));
        assertEquals(Tensor.from(type, "{0:[0.0, 5.0, 0.0], 1:[3.0, 0.0, -4.0], 2:[1.0, 0.0, 0.0], 3:[0.0, 0.0, 2.0], 4:[0.0, 1.0, 0.0]}"),
                     embedder.embed(Embedder.Input.of(IMAGE), document(), type));
    }

    @Test
    void token_embeddings_which_do_not_fit_the_config_or_the_type_fail_as_invalid_input() {
        var none = GgufEmbedderConfig.PoolingType.Enum.NONE;
        var embedder = new GgufEmbedder(config().poolingType(none).build(), ModelReference::value, new FakeRuntime());
        var wrongDimensions = "the pooling strategy 'none' gives an embedding of each token, " +
                              "so the type should have a mapped and an indexed dimension.";
        var problems = Map.of("tensor<float>(token{},x[4])", "the type needs 4 values for each token, but the model's token embedding size is 3.",
                              "tensor<int8>(token{},x[1])", "the type needs 8 values for each token, but the model's token embedding size is 3.",
                              "tensor<float>(token{},x[])", "the indexed dimension should have a size.",
                              "tensor<float>(a{},b{})", wrongDimensions,
                              "tensor<float>(a{},b{},x[3])", wrongDimensions);
        problems.forEach((type, problem) -> {
            var e = assertThrows(IllegalArgumentException.class, () -> embedder.embed("text", document(), TensorType.fromSpec(type)));
            assertEquals("Error in embedding to type '" + type + "': " + problem, e.getMessage());
        });

        // The model's own pooling is unknown, so the config must turn pooling off
        for (var pooling : List.of(GgufEmbedderConfig.PoolingType.Enum.UNSPECIFIED, GgufEmbedderConfig.PoolingType.Enum.MEAN)) {
            var runtime = new FakeRuntime();
            var pooled = new GgufEmbedder(withProjector().poolingType(pooling).build(), ModelReference::value, runtime);
            var type = TensorType.fromSpec("tensor<float>(token{},x[3])");
            for (var input : List.of(Embedder.Input.of("text"), Embedder.Input.of(IMAGE))) {
                var e = assertThrows(IllegalArgumentException.class, () -> pooled.embed(input, document(), type));
                assertEquals("Error in embedding to type 'tensor<float>(token{},x[3])': " +
                             "an embedding of each token needs the pooling strategy 'none'.", e.getMessage());
            }
            assertEquals(List.of(), runtime.evaluator.tokenEmbeddingPrompts);
        }
    }

    @Test
    void token_embeddings_are_cached_across_tensor_types() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(config().poolingType(GgufEmbedderConfig.PoolingType.Enum.NONE).build(), ModelReference::value, runtime);
        var context = document();

        embedder.embed("sofa", context, TensorType.fromSpec("tensor<float>(token{},x[3])"));
        embedder.embed("sofa", context, TensorType.fromSpec("tensor<bfloat16>(token{},x[2])"));

        assertEquals(List.of("sofa"), runtime.evaluator.tokenEmbeddingPrompts);
    }

    @Test
    void embedder_without_pooling_embeds_into_the_types_which_its_runtime_supports() {
        var tokensType = TensorType.fromSpec("tensor<float>(token{},x[3])");
        var config = withProjector().poolingType(GgufEmbedderConfig.PoolingType.Enum.NONE).build();
        var inTriton = new GgufEmbedder(config, ModelReference::value, new FakeRuntime());
        for (var input : List.of(Embedder.Input.of("sofa"), Embedder.Input.of(IMAGE))) {
            var e = assertThrows(IllegalArgumentException.class, () -> inTriton.embed(input, document(), TYPE));
            assertEquals("Error in embedding to type 'tensor<float>(x[3])': the pooling strategy 'none' gives an embedding of each token, " +
                         "so the type should have a mapped and an indexed dimension.", e.getMessage());
        }

        var runtime = new FakeRuntime();
        runtime.returnsTokenEmbeddings = false;
        var embedded = new GgufEmbedder(config, ModelReference::value, runtime);
        assertEquals(Tensor.from(TYPE, "[3.0, 0.0, 4.0]"), embedded.embed("sofa", document(), TYPE));
        var e = assertThrows(IllegalArgumentException.class, () -> embedded.embed("sofa", document(), tokensType));
        assertEquals("Error in embedding to type 'tensor<float>(token{},x[3])': an embedding of each token needs llama.cpp in Triton, " +
                     "which this container does not use.", e.getMessage());
    }

    @Test
    void response_with_the_text_tokens_alone_fails_for_an_image() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(withProjector().poolingType(GgufEmbedderConfig.PoolingType.Enum.NONE)
                                                       .promptTemplateDocument("{image} Describe the page").build(),
                                        ModelReference::value, runtime);
        var type = TensorType.fromSpec("tensor<float>(token{},x[3])");

        // The template has 3 tokens, and llama.cpp may add 3 tokens after the image
        runtime.evaluator.imageTokenEmbeddings = new float[6][3];
        var e = assertThrows(GgufEmbedder.Exception.class, () -> embedder.embed(Embedder.Input.of(IMAGE), document(), type));
        assertEquals("The response has 6 token embeddings for an image and 3 text tokens, so it lacks the image. " +
                     "Token embeddings of images need a model without causal attention", e.getMessage());

        runtime.evaluator.imageTokenEmbeddings = new float[7][3];
        assertEquals(7 * 3, embedder.embed(Embedder.Input.of(IMAGE), document(), type).size());
    }

    @Test
    void long_prompts_are_truncated_to_max_prompt_tokens_without_start_and_end_tokens() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(config().maxPromptTokens(5).build(), ModelReference::value, runtime);

        embedder.embed("a b c d e f", new Embedder.Context("test"), TYPE);

        assertEquals(List.of("a b c"), runtime.evaluator.embedded);

        // The prompt is counted as a whole: "query: a" is one token, so counting the fixed text apart would keep only "a b"
        var merging = new FakeRuntime();
        merging.evaluator.mergeAfterColon = true;
        new GgufEmbedder(config().maxPromptTokens(5).promptTemplateQuery("query: {text}").build(), ModelReference::value, merging)
                .embed("a b c d", query(), TYPE);
        assertEquals(List.of("query: a b c"), merging.evaluator.embedded);
    }

    @Test
    void token_ids_come_from_the_model() {
        var embedder = new GgufEmbedder(config().build(), ModelReference::value, new FakeRuntime());
        var context = new Embedder.Context("test");

        var tokens = embedder.embed("a b", context);

        assertEquals(List.of(97, 98), tokens);
        assertEquals("a b", embedder.decode(tokens, context));
    }

    @Test
    void request_deadline_is_passed_to_the_runtime() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(config().build(), ModelReference::value, runtime);
        var deadline = InvocationContext.Deadline.of(Duration.ofSeconds(10));

        embedder.embed("text", new Embedder.Context("test").setDeadline(deadline), TYPE);
        embedder.embed("text", new Embedder.Context("test"), TYPE);

        assertEquals(List.of(Optional.of(deadline.asInstant()), Optional.empty()), runtime.evaluator.deadlines);
    }

    @Test
    void invalid_input_keeps_its_type() {
        var runtime = new FakeRuntime();
        runtime.evaluator.failure = new InvalidInputException("too long");
        var embedder = new GgufEmbedder(config().build(), ModelReference::value, runtime);

        assertThrows(IllegalArgumentException.class, () -> embedder.embed("text", new Embedder.Context("test"), TYPE));
    }

    @Test
    void other_failures_are_gguf_embedder_exceptions() {
        var runtime = new FakeRuntime();
        runtime.evaluator.failure = new RuntimeException("engine failed");
        var embedder = new GgufEmbedder(config().build(), ModelReference::value, runtime);

        var e = assertThrows(GgufEmbedder.Exception.class, () -> embedder.embed("text", new Embedder.Context("test"), TYPE));
        assertEquals("engine failed", e.getMessage());
    }

    @Test
    void projector_and_image_tokens_go_to_the_runtime() {
        var runtime = new FakeRuntime();
        new GgufEmbedder(withProjector().imageMinTokens(250).imageMaxTokens(280).build(),
                         ModelReference::value, runtime).deconstruct();

        assertEquals(Optional.of(MMPROJ), runtime.mmprojPath);
        assertEquals(250, runtime.options.imageMinTokens());
        assertEquals(280, runtime.options.imageMaxTokens());
    }

    @Test
    void embeds_text_only_without_a_projector() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(config().build(), ModelReference::value, runtime);

        assertEquals(Set.of(Set.of(Embedder.Modality.TEXT)), embedder.supportedModalities());

        var e = assertThrows(IllegalArgumentException.class,
                             () -> embedder.embed(Embedder.Input.of(IMAGE), document(), TYPE));
        assertEquals("This embedder accepts text, but is given image", e.getMessage());

        assertEquals(Tensor.from(TYPE, "[3, 0, 4]"), embedder.embed(Embedder.Input.of("A title"), document(), TYPE));
        assertEquals(List.of("A title"), runtime.evaluator.embedded);
    }

    @Test
    void projector_is_not_resolved_for_a_runtime_which_does_not_load_it() {
        var runtime = new FakeRuntime();
        runtime.loadsMmproj = false;
        var resolved = new ArrayList<String>();
        var embedder = new GgufEmbedder(withProjector().build(), reference -> { resolved.add(reference.value().toString()); return reference.value(); },
                                        runtime);

        assertEquals(List.of(MODEL), resolved);
        assertEquals(Optional.empty(), runtime.mmprojPath);
        assertEquals(Set.of(Set.of(Embedder.Modality.TEXT)), embedder.supportedModalities());
    }

    @Test
    void template_with_the_image_first_reads_the_fixed_text_then_the_image_then_the_text() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(withProjector().promptTemplateDocument("passage: {image} {text}")
                                                       .promptTemplateDocument("passage: {image}").build(),
                                        ModelReference::value, runtime);

        assertEquals(Set.of(Set.of(Embedder.Modality.TEXT), Set.of(Embedder.Modality.IMAGE),
                            Set.of(Embedder.Modality.TEXT, Embedder.Modality.IMAGE)),
                     embedder.supportedModalities());

        assertEquals(Tensor.from(TYPE, "[3, 0, 4]"), embedder.embed(Embedder.Input.of("A title", IMAGE), document(), TYPE));
        embedder.embed(Embedder.Input.of(IMAGE), document(), TYPE);
        assertEquals(List.of(new ImageInput("passage: ", IMAGE, " A title"), new ImageInput("passage: ", IMAGE, "")),
                     runtime.evaluator.imageInputs);
    }

    @Test
    void default_template_reads_the_text_then_the_image() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(withProjector().build(), ModelReference::value, runtime);

        embedder.embed(Embedder.Input.of("A title", IMAGE), document(), TYPE);
        embedder.embed(Embedder.Input.of(IMAGE), query(), TYPE);

        assertEquals(List.of(new ImageInput("A title ", IMAGE, ""), new ImageInput("", IMAGE, "")),
                     runtime.evaluator.imageInputs);
    }

    @Test
    void blank_text_with_an_image_is_embedded_as_the_image_alone() {
        var runtime = new FakeRuntime();
        var withTemplates = new GgufEmbedder(withProjector().promptTemplateDocument("passage: {image} {text}")
                                                            .promptTemplateDocument("passage: {image}").build(),
                                             ModelReference::value, runtime);
        var withDefaultTemplate = new GgufEmbedder(withProjector().build(), ModelReference::value, runtime);

        for (var embedder : List.of(withTemplates, withDefaultTemplate)) {
            embedder.embed(Embedder.Input.of("", IMAGE), document(), TYPE);
            embedder.embed(Embedder.Input.of(" ", IMAGE), document(), TYPE);
        }

        assertEquals(List.of(new ImageInput("passage: ", IMAGE, ""), new ImageInput("passage: ", IMAGE, ""),
                             new ImageInput("", IMAGE, ""), new ImageInput("", IMAGE, "")),
                     runtime.evaluator.imageInputs);
    }

    @Test
    void max_prompt_tokens_truncates_the_text_alone_with_an_image() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(withProjector().maxPromptTokens(4).promptTemplateDocument("passage: {image} {text}").build(),
                                        ModelReference::value, runtime);

        embedder.embed(Embedder.Input.of("a b c d e", IMAGE), document(), TYPE);
        // 4 tokens, less the start and end tokens and the one token of the fixed text
        assertEquals(List.of(new ImageInput("passage: ", IMAGE, " a")), runtime.evaluator.imageInputs);
    }

    @Test
    void each_input_gets_the_prompt_template_of_its_destination_and_modalities() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(withProjector().promptTemplateQuery("task: search result | query: {text}")
                                                       .promptTemplateDocument("title: none | text: {text}")
                                                       .promptTemplateQuery("query: {text} {image}")
                                                       .promptTemplateDocument("text: {text} {image}")
                                                       .promptTemplateQuery("<|im_start|>user\n{image}Describe the image.<|im_end|>\n")
                                                       .promptTemplateDocument("<|im_start|>user\n{image}Describe the image.<|im_end|>\n")
                                                       .build(),
                                        ModelReference::value, runtime);

        embedder.embed("red sofa", query(), TYPE);
        embedder.embed("A red sofa", document(), TYPE);
        embedder.embed(Embedder.Input.of("red", IMAGE), query(), TYPE);
        embedder.embed(Embedder.Input.of("A red sofa", IMAGE), document(), TYPE);
        embedder.embed(Embedder.Input.of(IMAGE), query(), TYPE);
        embedder.embed(Embedder.Input.of(" ", IMAGE), document(), TYPE);

        assertEquals(List.of("task: search result | query: red sofa", "title: none | text: A red sofa"), runtime.evaluator.embedded);
        assertEquals(List.of(new ImageInput("query: red ", IMAGE, ""), new ImageInput("text: A red sofa ", IMAGE, ""),
                             new ImageInput("<|im_start|>user\n", IMAGE, "Describe the image.<|im_end|>\n"),
                             new ImageInput("<|im_start|>user\n", IMAGE, "Describe the image.<|im_end|>\n")),
                     runtime.evaluator.imageInputs);
    }

    @Test
    void templates_are_chosen_by_destination_and_inputs_without_a_template_are_embedded_alone() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(withProjector().promptTemplateQuery("Query: {text}")
                                                       .promptTemplateDocument("Passage: {text}")
                                                       .build(),
                                        ModelReference::value, runtime);

        embedder.embed("sofa", query(), TYPE);
        embedder.embed("sofa", document(), TYPE);
        embedder.embed(Embedder.Input.of("sofa", IMAGE), document(), TYPE);
        embedder.embed(Embedder.Input.of(IMAGE), document(), TYPE);

        assertEquals(List.of("Query: sofa", "Passage: sofa"), runtime.evaluator.embedded);
        assertEquals(List.of(new ImageInput("sofa ", IMAGE, ""), new ImageInput("", IMAGE, "")), runtime.evaluator.imageInputs);
    }

    @Test
    void max_prompt_tokens_truncates_the_text_alone_and_counts_the_fixed_text_of_the_template() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(config().maxPromptTokens(6).promptTemplateDocument("Represent: {text} Answer:").build(),
                                        ModelReference::value, runtime);

        embedder.embed("a b c d e", document(), TYPE);

        // 6 tokens, less the start and end tokens and the two tokens of the fixed text
        assertEquals(List.of("Represent: a b Answer:"), runtime.evaluator.embedded);
    }

    @Test
    void truncation_drops_the_space_which_the_detokenizer_adds_before_the_text() {
        var runtime = new FakeRuntime(new SentencePieceEvaluator());
        var embedder = new GgufEmbedder(withProjector().maxPromptTokens(6).promptTemplateDocument("Represent: {text} Answer:").build(),
                                        ModelReference::value, runtime);

        embedder.embed("a b c d e", document(), TYPE);
        embedder.embed(Embedder.Input.of("a b c d e", IMAGE), document(), TYPE);

        assertEquals(List.of("Represent: a b Answer:"), runtime.evaluator.embedded);
        // 6 tokens, less the start and end tokens and the 2 tokens of the fixed text " " with the added space
        assertEquals(List.of(new ImageInput("a b ", IMAGE, "")), runtime.evaluator.imageInputs);
    }

    @Test
    void truncation_cuts_more_text_while_the_truncated_prompt_has_too_many_tokens() {
        var runtime = new FakeRuntime(new SentencePieceEvaluator());
        var embedder = new GgufEmbedder(config().maxPromptTokens(5).build(), ModelReference::value, runtime);

        // The first 3 tokens are "</s> b c", which tokenizes to 4 tokens, since the tokenizer adds a space after </s>
        embedder.embed("</s>b c d e f", query(), TYPE);

        assertEquals(List.of("</s> b"), runtime.evaluator.embedded);
    }

    @Test
    void max_prompt_tokens_which_leave_no_room_for_the_text_fail_when_the_embedder_is_constructed() {
        var runtime = new FakeRuntime();
        var e = assertThrows(IllegalArgumentException.class,
                             () -> new GgufEmbedder(config().maxPromptTokens(4).promptTemplateQuery("a b {text} c").build(),
                                                    ModelReference::value, runtime));
        assertEquals("max-tokens 4 leaves no room for the text, since the template 'a b {text} c' has 3 tokens of its own", e.getMessage());
        assertTrue(runtime.evaluator.closed);
    }

    @Test
    void chat_template_puts_the_prompt_into_the_user_message_after_the_system_prompt_of_the_destination() {
        var runtime = new FakeRuntime();
        var embedder = new GgufEmbedder(withProjector().applyChatTemplate(true)
                                                       .systemPromptQuery("Find products for the query.")
                                                       .promptTemplateQuery("{image}{text}").promptTemplateDocument("{image}{text}")
                                                       .build(),
                                        ModelReference::value, runtime);

        embedder.embed("red sofa", query(), TYPE);
        embedder.embed("A red sofa", document(), TYPE);
        embedder.embed(Embedder.Input.of("A red sofa", IMAGE), document(), TYPE);
        embedder.embed("blue sofa", query(), TYPE);

        assertEquals(List.of("<|im_start|>system\nFind products for the query.<|im_end|>\n<|im_start|>user\nred sofa<|im_end|>\n<|im_start|>assistant\n",
                             "<|im_start|>user\nA red sofa<|im_end|>\n<|im_start|>assistant\n",
                             "<|im_start|>system\nFind products for the query.<|im_end|>\n<|im_start|>user\nblue sofa<|im_end|>\n<|im_start|>assistant\n"),
                     runtime.evaluator.embedded);
        assertEquals(List.of(new ImageInput("<|im_start|>user\n", IMAGE, "A red sofa<|im_end|>\n<|im_start|>assistant\n")),
                     runtime.evaluator.imageInputs);
        // The chat template is applied once for each destination, when the embedder is constructed
        assertEquals(2, runtime.evaluator.chatTemplateCalls);
    }

    @Test
    void unusable_chat_template_fails_when_the_embedder_is_constructed() {
        var changing = new FakeRuntime();
        changing.evaluator.chatTemplate = (system, user) -> "<start>" + user + user + "<end>";
        var e = assertThrows(IllegalStateException.class,
                             () -> new GgufEmbedder(config().applyChatTemplate(true).build(), ModelReference::value, changing));
        assertTrue(e.getMessage().startsWith("The chat template of this model does not put the user message into its text"), e.getMessage());
        assertTrue(changing.evaluator.closed);

        var failing = new FakeRuntime();
        failing.evaluator.chatTemplate = (system, user) -> { throw new RuntimeException("404 Not Found: /apply-template"); };
        var e2 = assertThrows(GgufEmbedder.Exception.class,
                              () -> new GgufEmbedder(config().applyChatTemplate(true).build(), ModelReference::value, failing));
        assertEquals("404 Not Found: /apply-template", e2.getMessage());
        assertTrue(failing.evaluator.closed);
    }

    @Test
    void invalid_prompt_templates_fail() {
        for (var template : List.of("{text} {text}", "{query} {text}", "no placeholder")) {
            var runtime = new FakeRuntime();
            assertThrows(IllegalArgumentException.class,
                         () -> new GgufEmbedder(config().promptTemplateQuery(template).build(), ModelReference::value, runtime),
                         template);
            assertTrue(runtime.modelPath == null || runtime.evaluator.closed, "A failed embedder keeps no model loaded");
        }

        var runtime = new FakeRuntime();
        var e = assertThrows(IllegalArgumentException.class,
                             () -> new GgufEmbedder(config().promptTemplateDocument("{text}").promptTemplateDocument("passage: {text}").build(),
                                                    ModelReference::value, runtime));
        assertEquals("There are two prompt templates for the modalities [text] and the destination DOCUMENT", e.getMessage());
        assertTrue(runtime.modelPath == null || runtime.evaluator.closed, "A failed embedder keeps no model loaded");
    }

    @Test
    void chat_template_of_a_model_without_one_gives_a_warning(@TempDir Path tempDir) throws IOException {
        var withTemplate = tempDir.resolve("with-template.gguf");
        var withoutTemplate = tempDir.resolve("without-template.gguf");
        Files.write(withTemplate, gguf("tokenizer.chat_template", "{{ messages[0].content }}"));
        Files.write(withoutTemplate, gguf("general.architecture", "gemma-embedding"));

        var warnings = new ArrayList<String>();
        var handler = new Handler() {
            @Override public void publish(LogRecord record) { if (record.getLevel() == Level.WARNING) warnings.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        var logger = Logger.getLogger(GgufEmbedder.class.getName());
        logger.addHandler(handler);
        try {
            new GgufEmbedder(config().applyChatTemplate(true).embeddingModel(ModelReference.valueOf(withTemplate.toString())).build(),
                             ModelReference::value, new FakeRuntime());
            new GgufEmbedder(config().embeddingModel(ModelReference.valueOf(withoutTemplate.toString())).build(),
                             ModelReference::value, new FakeRuntime());
            assertEquals(List.of(), warnings);

            new GgufEmbedder(config().applyChatTemplate(true).embeddingModel(ModelReference.valueOf(withoutTemplate.toString())).build(),
                             ModelReference::value, new FakeRuntime());
            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).startsWith("The GGUF embedder has <apply-chat-template>true</apply-chat-template>, " +
                                                  "but its model " + withoutTemplate + " has no chat template"),
                       warnings.get(0));
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    void chat_template_check_does_not_fail_on_unreadable_metadata(@TempDir Path tempDir) throws IOException {
        // The header of a GGUF file with an array of float32 whose size in bytes overflows a long
        var key = "general.x".getBytes(StandardCharsets.UTF_8);
        var buffer = ByteBuffer.allocate(4 + 4 + 8 + 8 + 8 + key.length + 4 + 4 + 8).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(1);
        buffer.putLong(key.length).put(key).putInt(9).putInt(6).putLong(Long.MAX_VALUE / 2);
        var corrupt = tempDir.resolve("corrupt.gguf");
        Files.write(corrupt, buffer.array());

        var config = config().applyChatTemplate(true).embeddingModel(ModelReference.valueOf(corrupt.toString())).build();
        assertDoesNotThrow(() -> new GgufEmbedder(config, ModelReference::value, new FakeRuntime()));
    }

    // The header of a GGUF file with one string value and no tensors
    private static byte[] gguf(String key, String value) {
        var keyBytes = key.getBytes(StandardCharsets.UTF_8);
        var valueBytes = value.getBytes(StandardCharsets.UTF_8);
        var buffer = ByteBuffer.allocate(4 + 4 + 8 + 8 + 8 + keyBytes.length + 4 + 8 + valueBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(1);
        buffer.putLong(keyBytes.length).put(keyBytes).putInt(8).putLong(valueBytes.length).put(valueBytes);
        return buffer.array();
    }

    private static Embedder.Context query() { return new Embedder.Context("query(q)"); }

    private static GgufEmbedderConfig.Builder withProjector() {
        var projector = new GgufEmbedderConfig.MultimodalProjector.Builder().model(ModelReference.valueOf(MMPROJ));
        return config().multimodalProjector(projector);
    }

    // A new context for each input, since a context caches embeddings
    private static Embedder.Context document() { return new Embedder.Context("product.embedding"); }

    private record ImageInput(String textBefore, Embedder.Image image, String textAfter) { }

    private static GgufEmbedderConfig.Builder config() {
        return new GgufEmbedderConfig.Builder().embeddingModel(ModelReference.valueOf(MODEL));
    }

    private static class FakeRuntime implements LlamacppRuntime {

        final FakeEvaluator evaluator;
        String modelPath;
        Optional<String> mmprojPath;
        LlamacppOptions options;
        boolean loadsMmproj = true;
        boolean returnsTokenEmbeddings = true;

        FakeRuntime() { this(new FakeEvaluator()); }

        FakeRuntime(FakeEvaluator evaluator) { this.evaluator = evaluator; }

        @Override
        public boolean loadsMmproj() { return loadsMmproj; }

        @Override
        public boolean returnsTokenEmbeddings() { return returnsTokenEmbeddings; }

        @Override
        public LlamacppEvaluator evaluatorOf(String modelPath, LlamacppOptions options) {
            return evaluatorOf(modelPath, Optional.empty(), options);
        }

        @Override
        public LlamacppEvaluator evaluatorOf(String modelPath, Optional<String> mmprojPath, LlamacppOptions options) {
            this.modelPath = modelPath;
            this.mmprojPath = mmprojPath;
            this.options = options;
            return evaluator;
        }

    }

    // Tokenizes each space-separated word to the code point of its first character, and applies a ChatML chat template.
    // With mergeAfterColon, a word ending in ':' and the word after it are one token instead, as BPE may merge tokens
    // across the end of fixed text, and the tokens are detokenized to their words.
    private static class FakeEvaluator implements LlamacppEvaluator {

        final List<String> embedded = new ArrayList<>();
        final List<ImageInput> imageInputs = new ArrayList<>();
        final List<Optional<Instant>> deadlines = new ArrayList<>();
        final List<String> tokenEmbeddingPrompts = new ArrayList<>();
        final List<ImageInput> tokenEmbeddingImageInputs = new ArrayList<>();
        float[][] tokenEmbeddings = { { 3, 0, 4 }, { 0, -2, 0 } };
        float[][] imageTokenEmbeddings = { { 0, 5, 0 }, { 3, 0, -4 }, { 1, 0, 0 }, { 0, 0, 2 }, { 0, 1, 0 } };
        RuntimeException failure;
        boolean closed;
        int chatTemplateCalls;
        boolean mergeAfterColon;
        final List<String> vocabulary = new ArrayList<>();
        // A chat template in the ChatML format, of a system message (or null) and a user message
        BiFunction<String, String, String> chatTemplate = (system, user) ->
                (system == null ? "" : "<|im_start|>system\n" + system + "<|im_end|>\n") +
                "<|im_start|>user\n" + user + "<|im_end|>\n<|im_start|>assistant\n";

        @Override
        public float[] embed(String text, Optional<Instant> deadline) {
            if (failure != null) throw failure;
            embedded.add(text);
            deadlines.add(deadline);
            return new float[] { 3, 0, 4 };
        }

        @Override
        public float[] embed(String textBefore, Embedder.Image image, String textAfter, Optional<Instant> deadline) {
            imageInputs.add(new ImageInput(textBefore, image, textAfter));
            return new float[] { 3, 0, 4 };
        }

        @Override
        public float[][] embedTokens(String text, Optional<Instant> deadline) {
            tokenEmbeddingPrompts.add(text);
            return tokenEmbeddings;
        }

        @Override
        public float[][] embedTokens(String textBefore, Embedder.Image image, String textAfter, Optional<Instant> deadline) {
            tokenEmbeddingImageInputs.add(new ImageInput(textBefore, image, textAfter));
            return imageTokenEmbeddings;
        }

        @Override
        public String applyChatTemplate(Optional<String> systemMessage, String userMessage, Optional<Instant> deadline) {
            chatTemplateCalls++;
            return chatTemplate.apply(systemMessage.orElse(null), userMessage);
        }

        @Override
        public int[] tokenize(String text, Optional<Instant> deadline) {
            var words = Arrays.stream(text.split(" ")).filter(word -> ! word.isEmpty()).toList();
            if ( ! mergeAfterColon) return words.stream().mapToInt(word -> word.codePointAt(0)).toArray();
            var tokens = new ArrayList<Integer>();
            for (int i = 0; i < words.size(); i++) {
                var token = words.get(i).endsWith(":") && i + 1 < words.size() ? words.get(i) + " " + words.get(++i) : words.get(i);
                if ( ! vocabulary.contains(token)) vocabulary.add(token);
                tokens.add(vocabulary.indexOf(token));
            }
            return tokens.stream().mapToInt(Integer::intValue).toArray();
        }

        @Override
        public String detokenize(int[] tokens, Optional<Instant> deadline) {
            return Arrays.stream(tokens).mapToObj(token -> mergeAfterColon ? vocabulary.get(token) : Character.toString(token))
                         .collect(Collectors.joining(" "));
        }

        @Override
        public void close() { closed = true; }

    }

    // Tokenizes as the SentencePiece tokenizer of llama.cpp does, with the special token </s>.
    // Each space starts a token, and the tokenizer adds a space at the start of the text and after each special token.
    // Detokenizes as jllama and llama-server do: they join the pieces of the tokens, which keeps the added spaces.
    private static class SentencePieceEvaluator extends FakeEvaluator {

        private static final String SPECIAL_TOKEN = "</s>";

        @Override
        public int[] tokenize(String text, Optional<Instant> deadline) {
            var tokens = new ArrayList<String>();
            for (var fragment : text.split("(?=" + SPECIAL_TOKEN + ")|(?<=" + SPECIAL_TOKEN + ")")) {
                if (fragment.equals(SPECIAL_TOKEN)) tokens.add(fragment);
                else if ( ! fragment.isEmpty()) Arrays.stream((" " + fragment).split("(?= )")).forEach(tokens::add);
            }

            for (var token : tokens)
                if ( ! vocabulary.contains(token)) vocabulary.add(token);
            return tokens.stream().mapToInt(vocabulary::indexOf).toArray();
        }

        @Override
        public String detokenize(int[] tokens, Optional<Instant> deadline) {
            return Arrays.stream(tokens).mapToObj(vocabulary::get).collect(Collectors.joining());
        }

    }

}
