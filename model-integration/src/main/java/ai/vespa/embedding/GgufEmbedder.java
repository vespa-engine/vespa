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
import java.util.logging.Level;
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
    private final boolean normalize;
    private final Set<Set<Modality>> supportedModalities;
    private final String prependQuery;
    private final String prependDocument;
    private final boolean imageFirst;
    private final Map<TemplateKey, PromptTemplate> promptTemplates;
    private final boolean chatTemplate;
    private final String systemPromptQuery;
    private final String systemPromptDocument;

    // The layout of each destination and supported modalities, resolved when the embedder is constructed,
    // so that a prompt template, chat template or max-tokens which cannot lay out an input fails then, not at the first input
    private final Map<LayoutKey, Layout> layouts;

    /**
     * The template of an input, and the number of tokens of its fixed text, counted when first needed.
     * A layout of a prompt template or the chat template counts them when the embedder is constructed, to check that
     * max-tokens leaves room for the text. The default layout, of the prefix of <prepend> and the order of image-first,
     * counts them at the first input with an image, so that an embedder without the new options makes no calls to
     * the runtime when it is constructed.
     */
    private final class Layout {

        private final PromptTemplate template;
        private final boolean isDefault;
        private volatile int fixedTokens = -1; // -1 until counted

        Layout(PromptTemplate template, boolean isDefault) {
            this.template = template;
            this.isDefault = isDefault;
        }

        PromptTemplate template() { return template; }

        /** Returns whether this is the default layout, of the prefix of <prepend> and the order of image-first. */
        boolean isDefault() { return isDefault; }

        int fixedTokens(Optional<Instant> deadline) {
            int count = fixedTokens;
            if (count < 0) fixedTokens = count = countFixedTokens(template, deadline);
            return count;
        }

    }

    /** The configured template of a destination, where an empty destination means both, and modalities. */
    private record TemplateKey(Optional<Context.DestinationType> destination, Set<Modality> modalities) { }

    private record LayoutKey(Context.DestinationType destination, Set<Modality> modalities) { }

    // The user message whose place in the applied chat template gives the text before and after an input.
    // A character of Unicode's private use area, which no chat template has.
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
        evaluator = runtime.evaluatorOf(modelPath, mmprojPath, toLlamacppOptions(config));

        maxPromptTokens = config.maxPromptTokens();
        normalize = config.normalize();
        prependQuery = config.prependQuery();
        prependDocument = config.prependDocument();
        imageFirst = config.imageFirst();
        promptTemplates = promptTemplatesOf(config);
        chatTemplate = config.chatTemplate();
        systemPromptQuery = config.systemPromptQuery();
        systemPromptDocument = config.systemPromptDocument();
        if (chatTemplate) warnIfNoChatTemplate(modelPath);

        supportedModalities = mmprojPath.isEmpty()
                ? Set.of(Set.of(Modality.TEXT))
                : Set.of(Set.of(Modality.TEXT), Set.of(Modality.IMAGE), Set.of(Modality.TEXT, Modality.IMAGE));
        try {
            layouts = resolveLayouts();
        } catch (RuntimeException e) {
            evaluator.close();
            throw e;
        }
    }

    /**
     * Warns if the model has no chat template, since llama.cpp then lays out inputs in a generic template (ChatML),
     * which the model is likely not trained with.
     */
    private static void warnIfNoChatTemplate(String modelPath) {
        try {
            if (GgufMetadata.stringValue(Path.of(modelPath), "tokenizer.chat_template").isEmpty())
                log.warning("The GGUF embedder has <chat-template/>, but its model " + modelPath + " has no chat template, " +
                            "so llama.cpp puts each input into a generic chat template (ChatML), which the model is likely " +
                            "not trained with. Remove <chat-template/> and write the layout the model expects in <prompt-template>");
        } catch (IOException | IllegalArgumentException e) {
            log.log(Level.FINE, "Could not read the chat template of " + modelPath, e);
        }
    }

    private static Map<TemplateKey, PromptTemplate> promptTemplatesOf(GgufEmbedderConfig config) {
        var templates = new HashMap<TemplateKey, PromptTemplate>();
        for (var configured : config.promptTemplate()) {
            var template = PromptTemplate.parse(configured.template());
            var destination = switch (configured.destination()) {
                case ALL -> Optional.<Context.DestinationType>empty();
                case QUERY -> Optional.of(Context.DestinationType.QUERY);
                case DOCUMENT -> Optional.of(Context.DestinationType.DOCUMENT);
            };
            if (templates.put(new TemplateKey(destination, template.modalities()), template) != null)
                throw new IllegalArgumentException("There are two prompt templates for the modalities " + template.modalities() +
                                                   " and the destination " + configured.destination());
        }
        return Map.copyOf(templates);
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
        var prompt = truncatedPrompt(text, layout(Set.of(Modality.TEXT), context), context);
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
     * Embeds a text, an image, or a text with an image, as one input, laid out by {@link #layout}.
     * The embedder leaves out a blank text, so that the model reads the image alone.
     * llama.cpp cannot count the tokens of an image before the embedding, so maxPromptTokens limits the text and the
     * fixed text of the layout, not the image.
     */
    @Override
    public Tensor embed(Input input, Context context, TensorType tensorType) {
        if (input.image().isEmpty() || ! supportedModalities.contains(input.modalities()))
            return Embedder.super.embed(input, context, tensorType);

        var image = input.image().get();
        var modalities = input.text().filter(t -> ! t.isBlank()).isPresent() ? Set.of(Modality.TEXT, Modality.IMAGE)
                                                                             : Set.of(Modality.IMAGE);
        var layout = layout(modalities, context);
        var text = modalities.contains(Modality.TEXT) ? truncateBeforeImage(input.text().get(), layout, context) : "";
        var split = layout.template().renderAroundImage(text);

        record CacheKey(String embedderId, String textBefore, Image image, String textAfter) { }
        var rawEmbedding = context.computeCachedValueIfAbsent(
                new CacheKey(context.getEmbedderId(), split.textBefore(), image, split.textAfter()),
                () -> wrapRuntimeException(() -> evaluator.embed(split.textBefore(), image, split.textAfter(), deadline(context))));
        return toTensor(rawEmbedding, tensorType);
    }

    private Layout layout(Set<Modality> modalities, Context context) {
        return layouts.get(new LayoutKey(context.getDestinationType(), modalities));
    }

    /**
     * Resolves the layout of each destination and supported modalities, see {@link #promptTemplateOf}.
     * For a layout of a prompt template or the chat template, checks that max-tokens leaves room for the text.
     */
    private Map<LayoutKey, Layout> resolveLayouts() {
        var layouts = new HashMap<LayoutKey, Layout>();
        for (var destination : Context.DestinationType.values()) {
            Optional<PromptTemplate.Split> chat = chatTemplate ? Optional.of(chatTemplateAround(destination)) : Optional.empty();
            for (var modalities : supportedModalities) {
                var key = new LayoutKey(destination, modalities);
                var promptTemplate = promptTemplateOf(key);
                var template = promptTemplate.orElseGet(() -> defaultTemplate(key));
                if (chat.isPresent()) template = template.wrap(chat.get().textBefore(), chat.get().textAfter());
                var layout = new Layout(template, promptTemplate.isEmpty() && chat.isEmpty());
                if ( ! layout.isDefault()) layout.fixedTokens(Optional.empty());
                layouts.put(key, layout);
            }
        }
        return Map.copyOf(layouts);
    }

    /**
     * Returns the prompt template of an input with these modalities and destination: the one of the input's
     * modalities and destination, then the one of its modalities for both destinations, or empty if there is none.
     * An input without a prompt template gets the default template, see {@link #defaultTemplate}.
     */
    private Optional<PromptTemplate> promptTemplateOf(LayoutKey key) {
        var template = promptTemplates.get(new TemplateKey(Optional.of(key.destination()), key.modalities()));
        if (template == null) template = promptTemplates.get(new TemplateKey(Optional.empty(), key.modalities()));
        return Optional.ofNullable(template);
    }

    /**
     * Returns the prefix of the destination followed by the input, with the image and the text in the order of
     * imageFirst, separated by a space.
     */
    private PromptTemplate defaultTemplate(LayoutKey key) {
        var prefix = key.destination() == Context.DestinationType.QUERY ? prependQuery : prependDocument;
        if (prefix.isBlank()) prefix = "";
        if (key.modalities().size() == 1) return PromptTemplate.of(prefix, List.copyOf(key.modalities()));
        return PromptTemplate.of(prefix, imageFirst ? List.of(Modality.IMAGE, Modality.TEXT) : List.of(Modality.TEXT, Modality.IMAGE));
    }

    /**
     * Returns the text before and after the user message in the model's chat template, after the system prompt of
     * the destination. The embedder finds them by applying the chat template to a marker, so the chat template must
     * put the user message into its text unchanged.
     */
    private PromptTemplate.Split chatTemplateAround(Context.DestinationType destination) {
        var systemPrompt = destination == Context.DestinationType.QUERY ? systemPromptQuery : systemPromptDocument;
        var applied = wrapRuntimeException(() -> evaluator.applyChatTemplate(Optional.of(systemPrompt).filter(p -> ! p.isEmpty()),
                                                                             USER_MESSAGE_MARKER, Optional.empty()));
        int start = applied.indexOf(USER_MESSAGE_MARKER);
        if (start < 0 || start != applied.lastIndexOf(USER_MESSAGE_MARKER))
            throw new IllegalStateException("The chat template of this model does not put the user message into its text " +
                                            "once and unchanged, so the embedder cannot lay out inputs with it: " + applied);
        return new PromptTemplate.Split(applied.substring(0, start), applied.substring(start + USER_MESSAGE_MARKER.length()));
    }

    /**
     * Returns the number of tokens of the fixed text of the template, and fails if max-tokens leaves no room for text.
     * Returns 0 when there is no max-tokens or no text, since the count is then not used.
     */
    private int countFixedTokens(PromptTemplate template, Optional<Instant> deadline) {
        if (maxPromptTokens <= 0 || ! template.modalities().contains(Modality.TEXT)) return 0;
        var fixedText = template.fixedText();
        int count = fixedText.isEmpty() ? 0 : wrapRuntimeException(() -> evaluator.tokenize(fixedText, deadline)).length;
        if (maxPromptTokens - 2 - count <= 0) // Reserve space for start and end token
            throw new IllegalArgumentException(Text.format("max-tokens %d leaves no room for the text, since the layout " +
                                                           "'%s' has %d tokens of its own",
                                                           maxPromptTokens, template.fixedText(), count));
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
     * Returns the prompt of a text input, truncated naively to the maximum number of tokens.
     * The prompt is tokenized as a whole, so that the count is that of the prompt the model reads. If it is too long:
     * - the default layout, of the prefix of <prepend> followed by the text, is cut at the end, as a whole
     * - any other layout keeps its fixed text, which may have special tokens, and loses as many tokens of the text
     *   as the prompt has too many
     * This method assumes that the tokens are independent, and that it can cut the token sequence at any position.
     */
    private String truncatedPrompt(String text, Layout layout, Context context) {
        var prompt = layout.template().render(text);
        if (maxPromptTokens <= 0) return prompt;
        var maxTokens = maxPromptTokens - 2; // Reserve space for start and end token
        var tokens = wrapRuntimeException(() -> evaluator.tokenize(prompt, deadline(context)));
        if (tokens.length <= maxTokens) return prompt;
        log.fine(() -> Text.format("Truncating prompt from %d to %d tokens", tokens.length, maxTokens));
        if (layout.isDefault())
            return wrapRuntimeException(() -> evaluator.detokenize(Arrays.copyOfRange(tokens, 0, maxTokens), deadline(context)));
        var textTokens = wrapRuntimeException(() -> evaluator.tokenize(text, deadline(context)));
        var keptTextTokens = Arrays.copyOfRange(textTokens, 0, Math.max(0, textTokens.length - (tokens.length - maxTokens)));
        return layout.template().render(wrapRuntimeException(() -> evaluator.detokenize(keptTextTokens, deadline(context))));
    }

    /**
     * Truncates the text of an input with an image naively, so that the text and the fixed text of the layout fit in
     * the maximum number of tokens. The text and the fixed text are counted apart, since llama.cpp cannot count the
     * tokens of the image, which lies between them.
     * This method assumes that the tokens are independent, and that it can cut the token sequence at any position.
     */
    private String truncateBeforeImage(String text, Layout layout, Context context) {
        if (maxPromptTokens <= 0) return text;
        var maxTextTokens = maxPromptTokens - 2 - layout.fixedTokens(deadline(context)); // Reserve space for start and end token
        var tokens = wrapRuntimeException(() -> evaluator.tokenize(text, deadline(context)));
        if (tokens.length <= maxTextTokens) return text;
        log.fine(() -> Text.format("Truncating text from %d to %d tokens", tokens.length, maxTextTokens));
        var truncatedTokens = Arrays.copyOfRange(tokens, 0, maxTextTokens);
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
