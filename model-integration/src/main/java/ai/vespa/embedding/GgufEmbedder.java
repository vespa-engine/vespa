// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.embedding;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import ai.vespa.modelintegration.llamacpp.EmbeddedLlamacppRuntime;
import ai.vespa.modelintegration.llamacpp.LlamacppEvaluator;
import ai.vespa.modelintegration.llamacpp.LlamacppOptions;
import ai.vespa.modelintegration.llamacpp.LlamacppRuntime;
import ai.vespa.modelintegration.utils.ModelPathHelper;
import com.yahoo.component.AbstractComponent;
import com.yahoo.component.annotation.Inject;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.process.OverloadException;
import com.yahoo.language.process.TimeoutException;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorType;
import com.yahoo.text.Text;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Embedder using GGUF file format through llama.cpp.
 * The injected LlamacppRuntime runs the model, through llama.cpp's Java bindings or in Triton Inference Server.
 *
 * @author bjorncs
 */
public class GgufEmbedder extends AbstractComponent implements Embedder {

    private static final Logger log = Logger.getLogger(GgufEmbedder.class.getName());
    private final LlamacppEvaluator evaluator;
    private final int maxPromptTokens;
    private final TextPrepender prepender;
    private final boolean normalize;
    private final boolean imageFirst;
    private final Set<Set<Modality>> supportedModalities;

    public static class Exception extends RuntimeException {
        public Exception(Throwable cause) { super(cause.getMessage(), cause); }
    }

    public GgufEmbedder(GgufEmbedderConfig config, ModelPathHelper helper) {
        this(config, helper, new EmbeddedLlamacppRuntime());
    }

    @Inject
    public GgufEmbedder(GgufEmbedderConfig config, ModelPathHelper helper, LlamacppRuntime runtime) {
        log.fine(() -> Text.format("Config: %s", config));
        var modelPath = helper.getModelPathResolvingIfNecessary(config.embeddingModelReference()).toString();

        if (config.multimodalProjector().size() > 1)
            throw new IllegalArgumentException("A GGUF embedder has at most one multimodal projector, but got " +
                                               config.multimodalProjector().size());
        if ( ! config.multimodalProjector().isEmpty() && ! runtime.loadsMmproj())
            log.warning("The llama.cpp runtime of this container does not load the multimodal projector of " + modelPath +
                        ", so the embedder embeds text only");

        // The helper downloads a projector given by a URL with a secret-ref, which is only needed if the runtime loads it.
        var mmprojPath = config.multimodalProjector().stream()
                               .filter(__ -> runtime.loadsMmproj())
                               .map(projector -> helper.getModelPathResolvingIfNecessary(projector.modelReference()).toString())
                               .findFirst();
        evaluator = runtime.evaluatorOf(modelPath, mmprojPath, toLlamacppOptions(config));

        maxPromptTokens = config.maxPromptTokens();
        prepender = new TextPrepender(config.prependQuery(), config.prependDocument());
        normalize = config.normalize();
        imageFirst = config.imageFirst();

        supportedModalities = mmprojPath.isEmpty()
                ? Set.of(Set.of(Modality.TEXT))
                : Set.of(Set.of(Modality.TEXT), Set.of(Modality.IMAGE), Set.of(Modality.TEXT, Modality.IMAGE));
    }

    static LlamacppOptions toLlamacppOptions(GgufEmbedderConfig config) {
        var pooling = config.poolingType() == GgufEmbedderConfig.PoolingType.Enum.UNSPECIFIED
                ? Optional.<LlamacppOptions.Pooling>empty()
                : Optional.of(LlamacppOptions.Pooling.valueOf(config.poolingType().name()));
        return new LlamacppOptions(config.parallel(),
                                config.contextSize(),
                                config.logicalMaxBatchSize(),
                                config.physicalMaxBatchSize(),
                                config.gpuLayers(),
                                pooling,
                                config.seed(),
                                config.threads() != 0 ? calculateThreadCount(config.threads()) : 0,
                                config.batchThreads() != 0 ? calculateThreadCount(config.batchThreads()) : 0,
                                config.continuousBatching(),
                                config.imageMinTokens(),
                                config.imageMaxTokens());
    }

    @Override
    public Tensor embed(String text, Context context, TensorType tensorType) {
        var prompt = prependAndTruncatePrompt(text, context);
        record CacheKey(String embedderId, String text){}
        var cacheKey = new CacheKey(context.getEmbedderId(), prompt);
        var rawEmbedding = context.computeCachedValueIfAbsent(cacheKey, () -> generateRawEmbedding(prompt, context));
        return toTensor(rawEmbedding, tensorType);
    }

    private Tensor toTensor(float[] rawEmbedding, TensorType tensorType) {
        if (tensorType.dimensions().size() != 1) {
            throw new IllegalArgumentException(
                    Text.format("Error in embedding to type '%s': should only have one dimension.", tensorType));
        }
        var dimension = tensorType.dimensions().get(0);
        if (!dimension.isIndexed()) {
            throw new IllegalArgumentException(
                    Text.format("Error in embedding to type '%s': dimension should be indexed.", tensorType));
        }
        var dimensionSize = dimension.size().orElseThrow();
        if (rawEmbedding.length != dimensionSize) {
            throw new IllegalArgumentException(
                    Text.format("Error in embedding to type '%s': expected dimension size %d, but got %d.", tensorType, dimensionSize, rawEmbedding.length));
        }
        var builder = Tensor.Builder.of(tensorType);
        for (int i = 0; i < dimensionSize; i++) {
            builder.cell(rawEmbedding[i], i);
        }
        var embedding = builder.build();
        return normalize ? EmbeddingNormalizer.normalize(embedding, tensorType) : embedding;
    }

    @Override
    public Set<Set<Modality>> supportedModalities() { return supportedModalities; }

    /**
     * Embeds a text, an image, or a text with an image, as one input.
     * The input starts with the prefix.
     * The image and the text follow in the order of imageFirst, with a space between them.
     * llama.cpp applies no template to embeddings, so the prefix and imageFirst must give the layout
     * the model was trained with.
     * A blank text is left out, so that the model reads the image alone, without a space.
     * The tokens of an image cannot be counted before the embedding, so maxPromptTokens truncates the text alone.
     */
    @Override
    public Tensor embed(Input input, Context context, TensorType tensorType) {
        // Embedder's default embeds a text alone, and rejects any image
        if (input.image().isEmpty() || ! supportedModalities.contains(input.modalities()))
            return Embedder.super.embed(input, context, tensorType);

        var image = input.image().get();
        var prefix = prepender.prepend("", context);
        var text = input.text().filter(t -> ! t.isBlank()).map(t -> truncate(t, context));
        var textBefore = text.isPresent() && ! imageFirst ? prefix + text.get() + " " : prefix;
        var textAfter = text.isPresent() && imageFirst ? " " + text.get() : "";

        record CacheKey(String embedderId, String textBefore, Image image, String textAfter) { }
        var rawEmbedding = context.computeCachedValueIfAbsent(
                new CacheKey(context.getEmbedderId(), textBefore, image, textAfter),
                () -> wrapRuntimeException(() -> evaluator.embed(textBefore, image, textAfter, deadline(context))));
        return toTensor(rawEmbedding, tensorType);
    }

    @Override
    public List<Integer> embed(String text, Context context) {
        return Arrays.stream(wrapRuntimeException(() -> evaluator.tokenize(text, deadline(context))))
                .boxed().toList();
    }

    @Override
    public String decode(List<Integer> tokens, Context context) {
        var tokenIds = tokens.stream().mapToInt(Integer::intValue).toArray();
        return wrapRuntimeException(() -> evaluator.detokenize(tokenIds, deadline(context)));
    }

    @Override
    public void deconstruct() {
        evaluator.close();
    }

    private String prependAndTruncatePrompt(String text, Context context) {
        return truncate(prepender.prepend(text, context), context);
    }

    /**
     * Naive truncation of the prompt to the maximum number of tokens.
     * Tokens are assumed to be independent and that the token sequence can be safely truncated at any position.
     */
    private String truncate(String prompt, Context context) {
        if (maxPromptTokens <= 0) return prompt;
        var tokens = wrapRuntimeException(() -> evaluator.tokenize(prompt, deadline(context)));
        var maxTruncatedLength = maxPromptTokens - 2; // Reserve space for start and end token
        if (tokens.length <= maxTruncatedLength) return prompt;
        log.fine(() -> Text.format("Truncating prompt from %d to %d tokens", tokens.length, maxTruncatedLength));
        var truncatedTokens = Arrays.copyOfRange(tokens, 0, maxTruncatedLength);
        return wrapRuntimeException(() -> evaluator.detokenize(truncatedTokens, deadline(context)));
    }

    private float[] generateRawEmbedding(String prompt, Context context) {
        return wrapRuntimeException(() -> evaluator.embed(prompt, deadline(context)));
    }

    // The request deadline, or empty to use the runtime's default timeout.
    private static Optional<Instant> deadline(Context context) {
        return context.getDeadline().map(deadline -> deadline.asInstant());
    }

    // Illegal input, timeouts and overload keep their types, which callers act on.
    private static <T> T wrapRuntimeException(Supplier<T> supplier) {
        try {
            return supplier.get();
        } catch (IllegalArgumentException | TimeoutException | OverloadException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new GgufEmbedder.Exception(e);
        }
    }

    /**
     * Calculates the number of threads to use based on the configuration value.
     * - If value > 0, use the absolute value.
     * - If value < 0, use as a ratio of available CPU cores.
     */
    private static int calculateThreadCount(double configValue) {
        if (configValue > 0) return (int) configValue; // Use absolute value
        int availableProcessors = java.lang.Runtime.getRuntime().availableProcessors();
        return (int) Math.round(availableProcessors * Math.abs(configValue));
    }
}
