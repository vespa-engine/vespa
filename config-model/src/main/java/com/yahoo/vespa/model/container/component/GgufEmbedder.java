// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.component;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.config.ModelReference;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.language.process.Embedder;
import com.yahoo.text.XML;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;
import com.yahoo.vespa.model.container.ml.GgufModelSpec;
import com.yahoo.vespa.model.container.ml.LlamacppModelOptions;
import org.w3c.dom.Element;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.yahoo.text.XML.getChildValue;
import static com.yahoo.vespa.model.container.ContainerModelEvaluation.GGUF_EMBEDDER_CLASS;
import static com.yahoo.vespa.model.container.ContainerModelEvaluation.INTEGRATION_BUNDLE_NAME;
import static com.yahoo.vespa.model.container.component.EmbedderPrependConfig.parsePrependElement;
import static com.yahoo.vespa.model.container.xml.ModelIdResolver.GGUF_MODEL;

/**
 * Configuration builder for the GGUF embedder component, which embeds with a GGUF model through llama.cpp.
 *
 * @author ingridhabrekke
 * @author glebashnik
 */
public class GgufEmbedder extends TypedComponent implements GgufEmbedderConfig.Producer, EmbedderComponent {

    /**
     * The tokens of a default prompt without a context size, as the default max-tokens of the Hugging Face embedder.
     * A text embedder leaves one of them free.
     */
    private static final int DEFAULT_PROMPT_TOKENS = 512;

    /** llama.cpp's default physical batch size (ubatch-size), in tokens. */
    public static final int LLAMACPP_DEFAULT_UBATCH_SIZE = 512;

    private static final int LLAMACPP_DEFAULT_BATCH_SIZE = 2048;

    /**
     * The tokens which an input may have around an image, in addition to max-tokens and image-max-tokens.
     * llama.cpp puts tokens around an image which mark its start and end.
     * Qwen-VL projectors put one token on each side: {@code <|vision_start|>} and {@code <|vision_end|>}.
     * Projectors which slice an image, such as those of MiniCPM-V and Idefics3, put markers around each slice and row.
     * Their markers can exceed this allowance.
     */
    public static final int IMAGE_MARKER_TOKEN_ALLOWANCE = 32;

    /**
     * The fewest max-tokens which leave a token of text.
     * {@code ai.vespa.embedding.GgufEmbedder} reserves 2 tokens of max-tokens for the start and end tokens.
     */
    private static final int MIN_MAX_TOKENS = 3;

    /**
     * The largest minimum of image tokens which llama.cpp sets for a projector, for HunyuanVL.
     * llama.cpp fails to load a projector with an image-max-tokens below the projector's minimum.
     * Some projectors read their minimum from the model file, and it can be larger.
     */
    private static final int LARGEST_PROJECTOR_MIN_IMAGE_TOKENS = 256;

    /**
     * The fewest tokens which a derived image-max-tokens gives an image.
     * Fewer tokens give a very coarse image, and fall below the minimum of some projectors, such as 64 for LFM2.
     * Limitation: a derived image-max-tokens can still be below the minimum of a projector, such as 256 for HunyuanVL.
     */
    private static final int MIN_DERIVED_IMAGE_TOKENS = 64;

    private final ApplicationContainerCluster cluster;
    private final ModelReference embeddingModel;
    private final Optional<ModelReference> multimodalProjector;
    private final Integer imageMinTokens;
    private final Integer imageMaxTokens;
    private final Integer maxPromptTokens;
    private final Boolean normalize;
    private final GgufEmbedderConfig.PoolingType.Enum poolingType;
    private final List<PromptTemplate> promptTemplates;
    private final Boolean applyChatTemplate;
    private final String systemPromptQuery;
    private final String systemPromptDocument;
    private final Integer parallel;
    private final Integer contextSize;
    private final Integer logicalMaxBatchSize;
    private final Integer physicalMaxBatchSize;
    private final Integer gpuLayers;
    private final Integer seed;
    private final Double threads;
    private final Double batchThreads;

    public GgufEmbedder(ApplicationContainerCluster cluster, Element xml, DeployState state) {
        super(GGUF_EMBEDDER_CLASS, INTEGRATION_BUNDLE_NAME, xml);
        this.cluster = cluster;
        var model = Model.fromXml(state, xml, "transformer-model", Set.of(GGUF_MODEL)).orElseThrow();
        var projector = Model.fromXml(state, xml, "multimodal-projector", Set.of(GGUF_MODEL));
        embeddingModel = model.modelReference();
        multimodalProjector = projector.map(Model::modelReference);
        imageMinTokens = getChildValue(xml, "image-min-tokens").map(Integer::parseInt).orElse(null);
        imageMaxTokens = getChildValue(xml, "image-max-tokens").map(Integer::parseInt).orElse(null);
        maxPromptTokens = getChildValue(xml, "max-tokens").map(Integer::parseInt).orElse(null);
        normalize = getChildValue(xml, "normalize").map(Boolean::parseBoolean).orElse(null);
        poolingType = getChildValue(xml, "pooling-strategy")
                .map(value -> GgufEmbedderConfig.PoolingType.Enum.valueOf(value.toUpperCase(Locale.ROOT)))
                .orElse(null);
        var embedderName = "GGUF embedder '" + getComponentId() + "' in cluster '" + cluster.getName() + "'";
        var prepend = parsePrependElement(xml);
        promptTemplates = prepend == null ? parsePromptTemplates(xml, embedderName)
                                          : prependTemplates(xml, prepend, multimodalProjector.isPresent(), embedderName);
        applyChatTemplate = getChildValue(xml, "apply-chat-template").map(Boolean::parseBoolean).orElse(null);
        var systemPrompt = XML.getChild(xml, "system-prompt");
        systemPromptQuery = systemPrompt == null ? null : systemPromptText(systemPrompt, "query");
        systemPromptDocument = systemPrompt == null ? null : systemPromptText(systemPrompt, "document");
        parallel = getChildValue(xml, "parallel").map(Integer::parseInt).orElse(null);
        contextSize = getChildValue(xml, "context-size").map(Integer::parseInt).orElse(null);
        logicalMaxBatchSize = getChildValue(xml, "logical-max-batch-size").map(Integer::parseInt).orElse(null);
        physicalMaxBatchSize = getChildValue(xml, "physical-max-batch-size").map(Integer::parseInt).orElse(null);
        gpuLayers = getChildValue(xml, "gpu-layers").map(Integer::parseInt).orElse(null);
        seed = getChildValue(xml, "seed").map(Integer::parseInt).orElse(null);
        threads = getChildValue(xml, "threads").map(Double::parseDouble).orElse(null);
        batchThreads = getChildValue(xml, "batch-threads").map(Double::parseDouble).orElse(null);

        cluster.registerMlModel(new GgufModelSpec(model.mlModelFile(), projector.map(Model::mlModelFile), llamacppModelOptions()));
    }

    // The config has the defaults of the options which services.xml leaves out.
    private LlamacppModelOptions llamacppModelOptions() {
        var builder = new GgufEmbedderConfig.Builder();
        getConfig(builder);
        return LlamacppModelOptions.of(new GgufEmbedderConfig(builder));
    }

    /**
     * Sets the token limits which services.xml leaves out, so that each parallel sequence holds one input.
     * Without a context size, llama.cpp sizes the KV cache for the trained context of the model.
     * llama-server lowers that context only when the model does not fit in device memory.
     * The KV cache of a trained context can take gigabytes.
     */
    @Override
    public void getConfig(GgufEmbedderConfig.Builder b) {
        setGivenOptions(b);
        var withDefaults = new GgufEmbedderConfig(setGivenOptions(new GgufEmbedderConfig.Builder()));
        int parallel = Math.max(1, withDefaults.parallel());

        var limits = inputLimits(withDefaults, parallel);
        int maxTokens = limits.promptTokens();
        int imageTokens = limits.imageTokens();
        if (maxPromptTokens == null) b.maxPromptTokens(maxTokens);
        if (multimodalProjector.isPresent() && imageMaxTokens == null) b.imageMaxTokens(imageTokens);
        int inputTokens = maxInputTokens(maxTokens, imageTokens, multimodalProjector.isPresent());

        int ubatchSize = withDefaults.physicalMaxBatchSize() > 0 ? withDefaults.physicalMaxBatchSize() : LLAMACPP_DEFAULT_UBATCH_SIZE;
        if (physicalMaxBatchSize == null) {
            // The physical batch is the smallest which is at least llama.cpp's default and meets two needs:
            // - llama.cpp reads a whole input in one physical batch, except llama-server with some pooling types, such as last-token.
            //   So the batch holds the longest input.
            // - llama-server lowers the image tokens to half of the physical batch,
            //   for a model with non-causal attention or without a KV cache.
            //   So the batch holds twice the image tokens.
            // Triton's llama.cpp backend also requires that parallel divides the physical batch.
            ubatchSize = roundUp(Math.max(LLAMACPP_DEFAULT_UBATCH_SIZE, Math.max(inputTokens, 2 * imageTokens)), parallel);

            // Triton's llama.cpp backend requires that each parallel sequence of a given context size holds a physical batch.
            // So the context lowers the batch.
            // If a sequence holds the longest input, the batch holds it too, since a smaller batch fails long inputs.
            // Since parallel must divide the batch, such a batch can exceed the sequence.
            // Triton's llama.cpp backend rejects such a batch when it loads the model.
            // A smaller batch would instead fail each long input at runtime.
            if (withDefaults.contextSize() > 0) {
                int sequenceTokens = withDefaults.contextSize() / parallel;
                int minUbatchSize = sequenceTokens >= inputTokens ? roundUp(inputTokens, parallel) : parallel;
                ubatchSize = Math.min(ubatchSize, Math.max(minUbatchSize, roundDown(sequenceTokens, parallel)));
            }

            // llama.cpp lowers the physical batch to a given logical batch, and parallel must still divide it
            if (logicalMaxBatchSize != null)
                ubatchSize = Math.min(ubatchSize, Math.max(parallel, roundDown(givenLogicalBatchSize(), parallel)));

            b.physicalMaxBatchSize(ubatchSize);
        }

        // llama.cpp lowers the physical batch to the logical batch
        if (logicalMaxBatchSize == null && ubatchSize > LLAMACPP_DEFAULT_BATCH_SIZE)
            b.logicalMaxBatchSize(ubatchSize);

        // Each parallel sequence holds the longest input and one more token.
        // llama-server rejects an input which fills its whole sequence, when it can split the input, as with last-token pooling.
        // Triton's llama.cpp backend also requires that each sequence holds a physical batch.
        if (contextSize == null)
            b.contextSize(Math.max(ubatchSize, inputTokens + 1) * parallel);
    }

    /**
     * The most tokens of the prompt and of the image of an input, where imageTokens is 0 without a projector.
     * The prompt has the text, the fixed text of the template, and the start and end tokens.
     */
    private record InputLimits(int promptTokens, int imageTokens) { }

    /**
     * Returns max-tokens and image-max-tokens, with defaults for those which services.xml leaves out.
     * The room for an input is what a given context size and given batches hold.
     * The defaults follow these rules, in order:
     * - Without a context size, the default prompt has 512 tokens.
     *   The default image has as many tokens as the prompt, between 256 and 512 tokens.
     *   A given batch can lower the input to its room.
     * - With a context size, the default input fills its room, so that a larger context gives longer inputs.
     * - When services.xml leaves out both limits, the prompt and the image share the input equally.
     *   The image gets at least 256 tokens, when the room holds twice as many.
     * - A default image gets at most half of the room, unless image-min-tokens is larger.
     *   A default image can exceed the default maximum of a projector, such as 256 for LFM2.
     * - A default max-tokens of a text embedder leaves one token of the input free.
     *   Without a context size, it is 511.
     * - A default max-tokens falls back when the room leaves no text in the prompt.
     *   A default image-max-tokens falls back when the room leaves less than 64 tokens for an image.
     *   Each falls back to its default without a context size.
     */
    private InputLimits inputLimits(GgufEmbedderConfig withDefaults, int parallel) {
        // Counts an image also in a cluster which does not load the projector.
        // The constructor derives the limits before the cluster chooses its runtime.
        boolean hasProjector = multimodalProjector.isPresent();
        int prompt = maxPromptTokens != null ? maxPromptTokens : DEFAULT_PROMPT_TOKENS;
        int minImage = withDefaults.imageMinTokens();
        // Limits an image like a default prompt, since a projector's default maximum can be thousands of tokens per image
        int image = ! hasProjector ? 0 : imageMaxTokens != null ? imageMaxTokens
                                                               : Math.max(Math.min(prompt, DEFAULT_PROMPT_TOKENS),
                                                                          Math.max(minImage, LARGEST_PROJECTOR_MIN_IMAGE_TOKENS));
        if (maxPromptTokens != null && ( ! hasProjector || imageMaxTokens != null)) return new InputLimits(prompt, image);

        int markers = hasProjector ? IMAGE_MARKER_TOKEN_ALLOWANCE : 0;
        int room = inputRoom(parallel);
        int input = contextSize != null && contextSize > 0 ? room : Math.min(room, prompt + image + markers);
        int free = input - markers - (maxPromptTokens != null ? prompt : 0) - (imageMaxTokens != null ? image : 0);

        // llama-server lowers the image tokens to half of the physical batch for some models, see getConfig.
        // A derived physical batch is at most the room, so a derived image gets at most half of the room.
        int maxDerivedImage = room / 2;

        int fittedPrompt = prompt;
        int fittedImage = image;
        if (maxPromptTokens == null && hasProjector && imageMaxTokens == null) {
            int derivedImage = maxDerivedImage >= LARGEST_PROJECTOR_MIN_IMAGE_TOKENS ? Math.max(free / 2, LARGEST_PROJECTOR_MIN_IMAGE_TOKENS)
                                                                                    : free / 2;
            fittedImage = Math.max(minImage, derivedImage);
            fittedPrompt = free - fittedImage;
        }
        else if (maxPromptTokens == null && hasProjector) {
            // An input leaves room in the sequence, unless the markers of its image take their whole allowance
            fittedPrompt = free;
        }
        else if (maxPromptTokens == null) {
            // A text input leaves one token of its sequence.
            // llama-server rejects an input which fills its whole sequence, when it can split the input.
            fittedPrompt = free - 1;
        }
        else {
            fittedImage = Math.max(minImage, Math.min(free, maxDerivedImage));
        }

        // Keeps the default of a limit when the room leaves too little for it.
        // A prompt without room for text fails at runtime, and a tiny image is below the minimum of many projectors.
        boolean imageTooSmall = hasProjector && imageMaxTokens == null && fittedImage < MIN_DERIVED_IMAGE_TOKENS;
        return new InputLimits(fittedPrompt < MIN_MAX_TOKENS ? prompt : fittedPrompt, imageTooSmall ? image : fittedImage);
    }

    /** Returns the most tokens of an input which the given context size and batches hold, or MAX_VALUE without them. */
    private int inputRoom(int parallel) {
        int room = Integer.MAX_VALUE;
        if (contextSize != null && contextSize > 0) {
            int sequenceTokens = contextSize / parallel;
            // A derived physical batch holds the input, and Triton's llama.cpp backend requires that parallel divides it
            room = physicalMaxBatchSize != null ? sequenceTokens : roundDown(sequenceTokens, parallel);
        }

        // llama.cpp reads a whole input in one physical batch, except llama-server with some pooling types.
        // llama.cpp also lowers the physical batch to the logical batch.
        if (physicalMaxBatchSize != null) room = Math.min(room, givenPhysicalBatchSize());
        if (logicalMaxBatchSize != null)
            room = Math.min(room, physicalMaxBatchSize != null ? givenLogicalBatchSize() : roundDown(givenLogicalBatchSize(), parallel));
        return room;
    }

    /** Returns the given physical batch size, where 0 or less means llama.cpp's default. */
    private int givenPhysicalBatchSize() {
        return physicalMaxBatchSize > 0 ? physicalMaxBatchSize : LLAMACPP_DEFAULT_UBATCH_SIZE;
    }

    /** Returns the given logical batch size, where 0 or less means llama.cpp's default. */
    private int givenLogicalBatchSize() {
        return logicalMaxBatchSize > 0 ? logicalMaxBatchSize : LLAMACPP_DEFAULT_BATCH_SIZE;
    }

    /**
     * Returns the most tokens which an input can have.
     * An input has the tokens of its prompt.
     * With a projector and image-max-tokens, an input also has the tokens of an image and its markers.
     */
    public static int maxInputTokens(GgufEmbedderConfig config) {
        return maxInputTokens(config.maxPromptTokens(), config.imageMaxTokens(), ! config.multimodalProjector().isEmpty());
    }

    private static int maxInputTokens(int maxPromptTokens, int imageMaxTokens, boolean hasProjector) {
        return hasProjector && imageMaxTokens > 0 ? maxPromptTokens + imageMaxTokens + IMAGE_MARKER_TOKEN_ALLOWANCE : maxPromptTokens;
    }

    private static int roundUp(int value, int multiple) {
        return (value + multiple - 1) / multiple * multiple;
    }

    private static int roundDown(int value, int multiple) {
        return value / multiple * multiple;
    }

    private GgufEmbedderConfig.Builder setGivenOptions(GgufEmbedderConfig.Builder b) {
        b.embeddingModel(embeddingModel);
        multimodalProjector.ifPresent(reference -> b.multimodalProjector(new GgufEmbedderConfig.MultimodalProjector.Builder().model(reference)));
        if (imageMinTokens != null) b.imageMinTokens(imageMinTokens);
        if (imageMaxTokens != null) b.imageMaxTokens(imageMaxTokens);
        if (maxPromptTokens != null) b.maxPromptTokens(maxPromptTokens);
        if (normalize != null) b.normalize(normalize);
        if (poolingType != null) b.poolingType(poolingType);
        for (var template : promptTemplates) {
            if (template.isForQueries()) b.promptTemplateQuery(template.template());
            if (template.isForDocuments()) b.promptTemplateDocument(template.template());
        }
        if (applyChatTemplate != null) b.applyChatTemplate(applyChatTemplate);
        if (systemPromptQuery != null) b.systemPromptQuery(systemPromptQuery);
        if (systemPromptDocument != null) b.systemPromptDocument(systemPromptDocument);
        if (parallel != null) b.parallel(parallel);
        if (contextSize != null) b.contextSize(contextSize);
        if (logicalMaxBatchSize != null) b.logicalMaxBatchSize(logicalMaxBatchSize);
        if (physicalMaxBatchSize != null) b.physicalMaxBatchSize(physicalMaxBatchSize);
        if (gpuLayers != null) b.gpuLayers(gpuLayers);
        if (seed != null) b.seed(seed);
        if (threads != null) b.threads(threads);
        if (batchThreads != null) b.batchThreads(batchThreads);
        return b;
    }

    /**
     * Images need the multimodal projector, and only Triton's llama.cpp backend loads one.
     * This method assumes that the projector has a vision encoder, since the deployment cannot read the projector file.
     * llama.cpp puts an image into the model's token sequence, so a model which takes an image also takes it
     * with a text.
     */
    @Override
    public Set<Set<Embedder.Modality>> supportedModalities() {
        if (multimodalProjector.isEmpty() || ! cluster.usesTritonForLlamacpp())
            return Set.of(Set.of(Embedder.Modality.TEXT));
        return Set.of(Set.of(Embedder.Modality.TEXT), Set.of(Embedder.Modality.IMAGE),
                      Set.of(Embedder.Modality.TEXT, Embedder.Modality.IMAGE));
    }

    /** The destination of a prompt template, where ALL is both queries and documents. */
    private enum Destination { ALL, QUERY, DOCUMENT }

    /** A prompt template for one destination, or for both. */
    private record PromptTemplate(Destination destination, String template) {

        boolean isForQueries() { return destination == Destination.QUERY || destination == Destination.ALL; }

        boolean isForDocuments() { return destination == Destination.DOCUMENT || destination == Destination.ALL; }

    }

    /** Matches a placeholder of a prompt template, such as {text}. */
    public static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_-]*)}");

    /** Returns the modalities of the placeholders {text} and {image} in the template. */
    public static Set<Embedder.Modality> modalitiesOf(String template) {
        var modalities = EnumSet.noneOf(Embedder.Modality.class);
        if (template.contains("{text}")) modalities.add(Embedder.Modality.TEXT);
        if (template.contains("{image}")) modalities.add(Embedder.Modality.IMAGE);
        return modalities;
    }

    /** Returns the prompt templates. An element with neither query nor document is for both destinations. */
    private static List<PromptTemplate> parsePromptTemplates(Element xml, String embedderName) {
        var templates = new ArrayList<PromptTemplate>();
        for (var element : XML.getChildren(xml, "prompt-template")) {
            var query = XML.getChild(element, "query");
            var document = XML.getChild(element, "document");

            if (query == null && document == null) {
                templates.add(new PromptTemplate(Destination.ALL, element.getTextContent()));
                continue;
            }

            if (query != null && document != null) {
                // The config holds query and document templates in separate lists, so this pairing exists only here
                var queryModalities = modalitiesOf(query.getTextContent());
                var documentModalities = modalitiesOf(document.getTextContent());
                if ( ! queryModalities.equals(documentModalities))
                    throw new IllegalArgumentException(embedderName + ": the query and document templates of a <prompt-template> " +
                                                       "must have the same placeholders, but the query template has " +
                                                       describe(queryModalities) + " and the document template has " +
                                                       describe(documentModalities));
            }

            if (query != null) templates.add(new PromptTemplate(Destination.QUERY, query.getTextContent()));

            if (document != null) templates.add(new PromptTemplate(Destination.DOCUMENT, document.getTextContent()));
        }

        return List.copyOf(templates);
    }

    /** Returns the prompt templates which put the prefix of {@code <prepend>} before each input. */
    private static List<PromptTemplate> prependTemplates(Element xml, EmbedderPrependConfig prepend, boolean hasProjector,
                                                         String embedderName) {
        // Without this check, <prepend> would replace the <prompt-template> elements without notice
        if ( ! XML.getChildren(xml, "prompt-template").isEmpty())
            throw new IllegalArgumentException(embedderName + ": <prepend> and <prompt-template> cannot be combined: " +
                                               "put the prefix into the prompt templates");

        for (var prefix : Stream.of(prepend.query(), prepend.document()).filter(Objects::nonNull).toList()) {
            // A prompt template has no escape for a literal {name}
            var placeholder = PLACEHOLDER.matcher(prefix);
            if (placeholder.find())
                throw new IllegalArgumentException(embedderName + ": the <prepend> prefix '" + prefix + "' cannot contain " +
                                                   placeholder.group() + ", since prompt templates read it as a placeholder");
        }

        var templates = new ArrayList<PromptTemplate>();
        addPrefixTemplates(templates, Destination.QUERY, prepend.query(), hasProjector);
        addPrefixTemplates(templates, Destination.DOCUMENT, prepend.document(), hasProjector);
        return List.copyOf(templates);
    }

    private static void addPrefixTemplates(List<PromptTemplate> templates, Destination destination, String prefix,
                                           boolean hasProjector) {
        // A destination without a prefix gets templates too, so that every input has a template
        var fixedText = prefix == null || prefix.isBlank() ? "" : prefix;
        templates.add(new PromptTemplate(destination, fixedText + "{text}"));
        if ( ! hasProjector) return;

        templates.add(new PromptTemplate(destination, fixedText + "{image}"));
        templates.add(new PromptTemplate(destination, fixedText + "{text} {image}"));
    }

    /**
     * Returns the system prompt of a destination.
     * An element without query and document children is a system prompt for both destinations.
     */
    private static String systemPromptText(Element systemPrompt, String destination) {
        if (XML.getChild(systemPrompt, "query") == null && XML.getChild(systemPrompt, "document") == null)
            return systemPrompt.getTextContent();
        return childText(systemPrompt, destination);
    }

    private static String childText(Element parent, String name) {
        var child = XML.getChild(parent, name);
        return child == null ? null : child.getTextContent();
    }

    private static String describe(Set<Embedder.Modality> modalities) {
        if (modalities.isEmpty()) return "no {text} or {image}";
        return modalities.size() == 2 ? "text and image" : modalities.iterator().next().name().toLowerCase(Locale.ROOT);
    }

}
