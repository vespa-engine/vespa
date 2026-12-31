// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.embedding;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import ai.vespa.modelintegration.llamacpp.EmbeddedLlamacppRuntime;
import ai.vespa.modelintegration.llamacpp.GgufMetadata;
import ai.vespa.modelintegration.llamacpp.LlamacppEvaluator;
import ai.vespa.modelintegration.llamacpp.LlamacppOptions;
import ai.vespa.modelintegration.llamacpp.LlamacppRuntime;
import ai.vespa.modelintegration.utils.ModelPathHelper;
import com.yahoo.component.AbstractComponent;
import com.yahoo.component.annotation.Inject;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.process.OverloadException;
import com.yahoo.language.process.TimeoutException;
import com.yahoo.tensor.IndexedTensor;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorType;
import com.yahoo.text.Text;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Embedder using GGUF file format through llama.cpp.
 * The injected LlamacppRuntime runs the model, through llama.cpp's Java bindings or in Triton Inference Server.
 *
 * @author bjorncs
 * @author glebashnik
 */
public class GgufEmbedder extends AbstractComponent implements Embedder {

    private static final Logger log = Logger.getLogger(GgufEmbedder.class.getName());
    private final LlamacppEvaluator evaluator;
    private final int maxPromptTokens;
    private final boolean normalize;
    private final boolean poolingIsNone;
    private final boolean runtimeReturnsTokenEmbeddings;
    private final Set<Set<Modality>> supportedModalities;

    // The template of each destination and supported modalities: its prompt template or the default template,
    // inside the model's chat template if the config sets applyChatTemplate
    private final Map<TemplateKey, PromptTemplate> templates;

    // The number of tokens of the fixed text of each template with {text} and {image}.
    // llama.cpp cannot count the tokens of an image, so maxPromptTokens limits the text by these counts.
    private final Map<TemplateKey, Integer> multimodalFixedTokenCounts;

    private record TemplateKey(Context.DestinationType destination, Set<Modality> modalities) { }

    // A user message whose position in the applied chat template gives the text before and after an input.
    // It is a character of Unicode's private use area, which a chat template is unlikely to hold.
    private static final String USER_MESSAGE_MARKER = "\uE000";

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

        // A projector can be a large download, so the embedder resolves it only for a runtime which loads it.
        var mmprojPath = config.multimodalProjector().stream()
                               .filter(__ -> runtime.loadsMmproj())
                               .map(projector -> helper.getModelPathResolvingIfNecessary(projector.modelReference()).toString())
                               .findFirst();

        var promptTemplates = promptTemplatesOf(config);
        evaluator = runtime.evaluatorOf(modelPath, mmprojPath, toLlamacppOptions(config));

        maxPromptTokens = config.maxPromptTokens();
        normalize = config.normalize();
        poolingIsNone = config.poolingType() == GgufEmbedderConfig.PoolingType.Enum.NONE;
        runtimeReturnsTokenEmbeddings = runtime.returnsTokenEmbeddings();

        if (config.applyChatTemplate()) warnIfNoChatTemplate(modelPath);

        supportedModalities = mmprojPath.isEmpty()
                ? Set.of(Set.of(Modality.TEXT))
                : Set.of(Set.of(Modality.TEXT), Set.of(Modality.IMAGE), Set.of(Modality.TEXT, Modality.IMAGE));

        try {
            // An unusable template fails here, at construction, not at the first input
            templates = resolveTemplates(promptTemplates, config);
            var counts = new HashMap<TemplateKey, Integer>();
            for (var entry : templates.entrySet()) {
                int count = countFixedTokens(entry.getValue()); // Fails if maxPromptTokens leaves no room for the text
                if (entry.getKey().modalities().equals(Set.of(Modality.TEXT, Modality.IMAGE)))
                    counts.put(entry.getKey(), count);
            }
            multimodalFixedTokenCounts = Map.copyOf(counts);
        } catch (RuntimeException e) {
            evaluator.close();
            throw e;
        }
    }

    /**
     * Warns if the model has no chat template, since llama.cpp then uses a generic chat template (ChatML),
     * which the model is likely not trained with.
     */
    private static void warnIfNoChatTemplate(String modelPath) {
        try {
            if (GgufMetadata.stringValue(Path.of(modelPath), "tokenizer.chat_template").isEmpty())
                log.warning("The GGUF embedder has <apply-chat-template>true</apply-chat-template>, " +
                            "but its model " + modelPath + " has no chat template, " +
                            "so llama.cpp puts each input into a generic chat template (ChatML), which the model is likely " +
                            "not trained with. Remove <apply-chat-template>, and write the text the model expects " +
                            "around each input in <prompt-template>");
        } catch (IOException | RuntimeException e) { // A check which only warns must not fail the embedder
            log.log(Level.FINE, "Could not read the chat template of " + modelPath, e);
        }
    }

    private static Map<TemplateKey, PromptTemplate> promptTemplatesOf(GgufEmbedderConfig config) {
        var promptTemplates = new HashMap<TemplateKey, PromptTemplate>();
        addPromptTemplates(promptTemplates, Context.DestinationType.QUERY, config.promptTemplateQuery());
        addPromptTemplates(promptTemplates, Context.DestinationType.DOCUMENT, config.promptTemplateDocument());
        return Map.copyOf(promptTemplates);
    }

    private static void addPromptTemplates(Map<TemplateKey, PromptTemplate> promptTemplates, Context.DestinationType destination,
                                           List<String> configured) {
        for (var text : configured) {
            var template = PromptTemplate.parse(text);
            if (promptTemplates.put(new TemplateKey(destination, template.modalities()), template) != null)
                throw new IllegalArgumentException("There are two prompt templates for the modalities " + template.modalities() +
                                                   " and the destination " + destination);
        }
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

    /**
     * Embeds a text in the template of its destination.
     * A dense tensor type with one dimension gets one embedding of the text.
     * A type with a mapped and an indexed dimension gets the embedding of each token, labeled by the token's position.
     * Token embeddings need the pooling strategy 'none' and a runtime which returns them.
     * With such a runtime, this pooling strategy does not support a dense type.
     */
    @Override
    public Tensor embed(String text, Context context, TensorType tensorType) {
        boolean embedsTokens = isTokenEmbeddingsType(tensorType);
        validateTensorType(embedsTokens, context, tensorType);

        var template = templates.get(new TemplateKey(context.getDestinationType(), Set.of(Modality.TEXT)));
        var prompt = truncatedPrompt(text, template, context);

        if (embedsTokens) {
            record TokensCacheKey(String embedderId, String prompt) { }
            var tokenEmbeddings = context.computeCachedValueIfAbsent(
                    new TokensCacheKey(context.getEmbedderId(), prompt),
                    () -> wrapRuntimeException(() -> evaluator.embedTokens(prompt, deadline(context))));
            return toTokenTensor(tokenEmbeddings, tensorType);
        }

        record CacheKey(String embedderId, String prompt){}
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
        if (rawEmbedding.length < dimensionSize) {
            throw new IllegalArgumentException(
                    Text.format("Error in embedding to type '%s': the dimension size %d is larger than the model's embedding size %d.",
                                tensorType, dimensionSize, rawEmbedding.length));
        }

        // Keeps the first values, which form a smaller embedding for a Matryoshka model
        var builder = Tensor.Builder.of(tensorType);
        for (int i = 0; i < dimensionSize; i++) {
            builder.cell(rawEmbedding[i], i);
        }
        var embedding = builder.build();
        return normalize ? EmbeddingNormalizer.normalize(embedding, tensorType) : embedding;
    }

    /** Returns whether the type has a mapped dimension for the tokens and an indexed dimension for their embeddings. */
    private static boolean isTokenEmbeddingsType(TensorType type) {
        return type.dimensions().size() == 2 && type.mappedSubtype().rank() == 1;
    }

    private void validateTensorType(boolean embedsTokens, Context context, TensorType type) {
        if ( ! embedsTokens) {
            // A runtime without token embeddings returns one embedding of an input also without pooling
            if (poolingIsNone && runtimeReturnsTokenEmbeddings)
                throw new IllegalArgumentException(
                        Text.format("Error in embedding to type '%s': the pooling strategy 'none' gives an embedding of each token, " +
                                    "so the type should have a mapped and an indexed dimension.", type));
            return;
        }

        if ( ! poolingIsNone)
            throw new IllegalArgumentException(
                    Text.format("Error in embedding to type '%s': an embedding of each token needs the pooling strategy 'none'.", type));
        if ( ! runtimeReturnsTokenEmbeddings)
            throw new IllegalArgumentException(
                    Text.format("Error in embedding to type '%s': an embedding of each token needs llama.cpp in Triton, " +
                                "which this container does not use.", type));
        if (type.indexedSubtype().dimensions().get(0).size().isEmpty())
            throw new IllegalArgumentException(
                    Text.format("Error in embedding to type '%s': the indexed dimension should have a size.", type));
        if (type.valueType() == TensorType.Value.INT8 && context.getDestinationType() == Context.DestinationType.QUERY)
            throw new IllegalArgumentException(
                    Text.format("Error in embedding to type '%s': a query should have float token embeddings, " +
                                "also when the documents have packed bits.", type));
    }

    /**
     * Returns the embeddings of the tokens of an image with the text around it.
     * llama-server decodes an image apart from the text for a model with causal attention.
     * Its response then holds only the tokens after the image, without an error.
     * This method therefore fails when the response has no more tokens than the text.
     */
    private float[][] embedImageTokens(PromptTemplate.Split text, Image image, Context context) {
        int textTokenCount = countTokens(text.textBefore(), context) + countTokens(text.textAfter(), context);

        var tokenEmbeddings = evaluator.embedTokens(text.textBefore(), image, text.textAfter(), deadline(context));
        // After an image, llama.cpp may add one or two end markers of the image and an end token of the text
        if (tokenEmbeddings.length <= textTokenCount + 3)
            throw new IllegalStateException("The response has " + tokenEmbeddings.length + " token embeddings for an image and " +
                                            textTokenCount + " text tokens, so it lacks the image. " +
                                            "Token embeddings of images need a model without causal attention");
        return tokenEmbeddings;
    }

    private int countTokens(String text, Context context) {
        return text.isEmpty() ? 0 : evaluator.tokenize(text, deadline(context)).length;
    }

    /**
     * Returns the token embeddings as a tensor with the layout of {@link ColBertEmbedder}.
     * The tensor has the first values of each embedding, or for an int8 type their signs, packed into bits.
     */
    private Tensor toTokenTensor(float[][] tokenEmbeddings, TensorType type) {
        boolean packsBits = type.valueType() == TensorType.Value.INT8;
        int dimensionSize = type.indexedSubtype().dimensions().get(0).size().orElseThrow().intValue();
        int keptValues = packsBits ? 8 * dimensionSize : dimensionSize;

        var values = new float[tokenEmbeddings.length * keptValues];
        for (int token = 0; token < tokenEmbeddings.length; token++) {
            var embedding = tokenEmbeddings[token];
            if (embedding.length < keptValues)
                throw new IllegalArgumentException(
                        Text.format("Error in embedding to type '%s': the type needs %d values for each token, " +
                                    "but the model's token embedding size is %d.", type, keptValues, embedding.length));

            // The norm of the kept values, since these should have unit length. A zero embedding stays zero.
            double norm = normalize ? norm(embedding, keptValues) : 1;
            double scale = norm > 0 ? 1 / norm : 1;
            for (int i = 0; i < keptValues; i++)
                values[token * keptValues + i] = (float) (embedding[i] * scale);
        }

        var valuesType = new TensorType.Builder(TensorType.Value.FLOAT)
                .indexed("d0", 1).indexed("d1", tokenEmbeddings.length).indexed("d2", keptValues).build();
        var tokens = IndexedTensor.Builder.of(valuesType, values).build();
        return packsBits ? ColBertEmbedder.toBitTensor(tokens, type, tokenEmbeddings.length)
                         : ColBertEmbedder.toFloatTensor(tokens, type, tokenEmbeddings.length);
    }

    private static double norm(float[] embedding, int length) {
        double sumOfSquares = 0;
        for (int i = 0; i < length; i++)
            sumOfSquares += (double) embedding[i] * embedding[i];
        return Math.sqrt(sumOfSquares);
    }

    @Override
    public Set<Set<Modality>> supportedModalities() { return supportedModalities; }

    /**
     * Embeds a text, an image, or a text with an image, as one input, in the template of its destination and modalities.
     * The tensor type chooses between one embedding and token embeddings, as in {@link #embed(String, Context, TensorType)}.
     * The embedder leaves out a blank text, so that the model reads the image alone.
     * llama.cpp cannot count the tokens of an image before the embedding, so maxPromptTokens limits the text and the
     * fixed text of the template, not the image.
     */
    @Override
    public Tensor embed(Input input, Context context, TensorType tensorType) {
        if (input.image().isEmpty() || ! supportedModalities.contains(input.modalities()))
            return Embedder.super.embed(input, context, tensorType);

        boolean embedsTokens = isTokenEmbeddingsType(tensorType);
        validateTensorType(embedsTokens, context, tensorType);

        var image = input.image().get();
        var modalities = input.text().filter(t -> ! t.isBlank()).isPresent() ? Set.of(Modality.TEXT, Modality.IMAGE)
                                                                             : Set.of(Modality.IMAGE);
        var key = new TemplateKey(context.getDestinationType(), modalities);
        var text = modalities.contains(Modality.TEXT)
                   ? truncatedInputText(input.text().get(), multimodalFixedTokenCounts.get(key), context)
                   : "";
        var split = templates.get(key).renderAroundImage(text);

        if (embedsTokens) {
            record TokensCacheKey(String embedderId, String textBefore, Image image, String textAfter) { }
            var tokenEmbeddings = context.computeCachedValueIfAbsent(
                    new TokensCacheKey(context.getEmbedderId(), split.textBefore(), image, split.textAfter()),
                    () -> wrapRuntimeException(() -> embedImageTokens(split, image, context)));
            return toTokenTensor(tokenEmbeddings, tensorType);
        }

        record CacheKey(String embedderId, String textBefore, Image image, String textAfter) { }
        var rawEmbedding = context.computeCachedValueIfAbsent(
                new CacheKey(context.getEmbedderId(), split.textBefore(), image, split.textAfter()),
                () -> wrapRuntimeException(() -> evaluator.embed(split.textBefore(), image, split.textAfter(), deadline(context))));
        return toTensor(rawEmbedding, tensorType);
    }

    /** Returns the template of each destination and supported modalities. */
    private Map<TemplateKey, PromptTemplate> resolveTemplates(Map<TemplateKey, PromptTemplate> promptTemplates,
                                                              GgufEmbedderConfig config) {
        var resolved = new HashMap<TemplateKey, PromptTemplate>();
        for (var destination : Context.DestinationType.values()) {
            var systemPrompt = destination == Context.DestinationType.QUERY ? config.systemPromptQuery()
                                                                            : config.systemPromptDocument();
            Optional<PromptTemplate.Split> chat = config.applyChatTemplate() ? Optional.of(chatTemplateAround(systemPrompt))
                                                                             : Optional.empty();
            for (var modalities : supportedModalities) {
                var key = new TemplateKey(destination, modalities);
                var template = promptTemplates.getOrDefault(key, defaultTemplate(modalities));
                if (chat.isPresent()) template = template.wrap(chat.get().textBefore(), chat.get().textAfter());
                resolved.put(key, template);
            }
        }

        return Map.copyOf(resolved);
    }

    /** Returns the template of an input without a prompt template: the input alone, with the text before the image. */
    private static PromptTemplate defaultTemplate(Set<Modality> modalities) {
        if (modalities.equals(Set.of(Modality.TEXT))) return PromptTemplate.parse("{text}");
        if (modalities.equals(Set.of(Modality.IMAGE))) return PromptTemplate.parse("{image}");
        return PromptTemplate.parse("{text} {image}");
    }

    /**
     * Returns the text before and after the user message in the model's chat template.
     * The text before the user message includes the system prompt.
     */
    private PromptTemplate.Split chatTemplateAround(String systemPrompt) {
        var applied = wrapRuntimeException(() -> evaluator.applyChatTemplate(Optional.of(systemPrompt).filter(p -> ! p.isEmpty()),
                                                                             USER_MESSAGE_MARKER, Optional.empty()));

        int start = applied.indexOf(USER_MESSAGE_MARKER);
        if (start < 0 || start != applied.lastIndexOf(USER_MESSAGE_MARKER))
            throw new IllegalStateException("The chat template of this model does not put the user message into its text " +
                                            "once and unchanged, so the embedder cannot put inputs into it: " + applied);

        return new PromptTemplate.Split(applied.substring(0, start), applied.substring(start + USER_MESSAGE_MARKER.length()));
    }

    /**
     * Returns the number of tokens of the fixed text of the template, or 0 without maxPromptTokens or {text}.
     *
     * @throws IllegalArgumentException if maxPromptTokens leaves no room for the text
     */
    private int countFixedTokens(PromptTemplate template) {
        if (maxPromptTokens <= 0 || ! template.modalities().contains(Modality.TEXT)) return 0;

        var fixedText = template.fixedText();
        int count = fixedText.isEmpty() ? 0 : wrapRuntimeException(() -> evaluator.tokenize(fixedText, Optional.empty())).length;

        if (maxPromptTokens - 2 - count <= 0) // Reserve space for start and end token
            throw new IllegalArgumentException(Text.format("max-tokens %d leaves no room for the text, since the template " +
                                                           "'%s' has %d tokens of its own",
                                                           maxPromptTokens, template, count));

        return count;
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

    /**
     * Returns the prompt of a text input, truncated to maxPromptTokens, which include the start and end tokens.
     * For example, if each word is one token, the template "Represent: {text} Answer:", the text "a b c d e"
     * and maxPromptTokens 6 give "Represent: a b Answer:".
     * The fixed text stays whole, since it may have special tokens, and the text loses tokens at its end.
     * The truncation is naive: it cuts the token sequence at a token, whether or not a word ends there.
     */
    private String truncatedPrompt(String text, PromptTemplate template, Context context) {
        var prompt = template.render(text);
        if (maxPromptTokens <= 0) return prompt;

        var maxTokens = maxPromptTokens - 2; // Reserve space for start and end token
        var tokens = tokenize(prompt, context);
        if (tokens.length <= maxTokens) return prompt;

        log.fine(() -> Text.format("Truncating prompt from %d to %d tokens", tokens.length, maxTokens));
        // A template without fixed text renders the text alone, so the tokens of the prompt are the tokens of the text
        var textTokens = template.fixedText().isEmpty() ? tokens : tokenize(text, context);
        var keptTokenCount = textTokens.length - (tokens.length - maxTokens);
        return renderTruncated(text, textTokens, keptTokenCount, template::render, maxTokens, context);
    }

    /**
     * Returns the text of an input with an image, truncated so that the text and the fixed text of the template fit in
     * maxPromptTokens, which include the start and end tokens.
     * The image does not count, since llama.cpp cannot count its tokens.
     * For example, if each word is one token, the template "passage: {image} {text}", the text "a b c d e"
     * and maxPromptTokens 4 give the text "a".
     * The truncation is naive: it cuts the token sequence at a token, whether or not a word ends there.
     */
    private String truncatedInputText(String text, int fixedTokenCount, Context context) {
        if (maxPromptTokens <= 0) return text;

        var maxTextTokens = maxPromptTokens - 2 - fixedTokenCount; // Reserve space for start and end token
        var tokens = tokenize(text, context);
        if (tokens.length <= maxTextTokens) return text;

        log.fine(() -> Text.format("Truncating text from %d to %d tokens", tokens.length, maxTextTokens));
        return renderTruncated(text, tokens, maxTextTokens, UnaryOperator.identity(), maxTextTokens, context);
    }

    /**
     * Renders the start of the text which has keptTokenCount of its tokens, and keeps fewer tokens until the rendering
     * has at most maxTokens tokens.
     */
    private String renderTruncated(String text, int[] textTokens, int keptTokenCount, UnaryOperator<String> render,
                                   int maxTokens, Context context) {
        while (true) {
            var rendering = render.apply(textStart(text, textTokens, Math.max(0, keptTokenCount), context));

            // Detokenized tokens may tokenize to more tokens, such as when a space follows a special token
            int excessTokens = tokenize(rendering, context).length - maxTokens;
            if (excessTokens <= 0 || keptTokenCount <= 0) return rendering;

            keptTokenCount -= excessTokens;
        }
    }

    /** Returns the start of the text which has the given number of its tokens. */
    private String textStart(String text, int[] textTokens, int tokenCount, Context context) {
        if (tokenCount == 0) return "";

        var start = wrapRuntimeException(() -> evaluator.detokenize(Arrays.copyOf(textTokens, tokenCount), deadline(context)));

        // A cut inside a character keeps only its first bytes, which jllama and llama-server detokenize to U+FFFD
        while (start.endsWith("\uFFFD")) start = start.substring(0, start.length() - 1);

        // jllama and llama-server join the pieces of the tokens, so they keep the space which a SentencePiece tokenizer
        // adds before the text
        boolean hasAddedSpace = ! text.startsWith(start) && start.startsWith(" ") && text.startsWith(start.substring(1));
        return hasAddedSpace ? start.substring(1) : start;
    }

    private int[] tokenize(String text, Context context) {
        return wrapRuntimeException(() -> evaluator.tokenize(text, deadline(context)));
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
