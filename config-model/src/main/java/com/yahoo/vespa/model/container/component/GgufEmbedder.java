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

    /** {@code ai.vespa.embedding.GgufEmbedder} reserves 2 tokens of max-tokens for the start and end tokens, and the text needs 1. */
    private static final int MIN_MAX_TOKENS = 3;

    /**
     * The fewest tokens which a derived image-max-tokens gives an image.
     * llama.cpp fails to load a projector with an image-max-tokens below the projector's minimum.
     * The largest minimum which llama.cpp b12563 sets for a projector is 256, for HunyuanVL.
     * Some projectors read their minimum from the model file, and it can be larger.
     */
    private static final int MIN_DERIVED_IMAGE_TOKENS = 256;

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
            // Triton's llama.cpp backend then rejects the options.
            if (withDefaults.contextSize() > 0) {
                int sequenceTokens = withDefaults.contextSize() / parallel;
                int minUbatchSize = sequenceTokens >= inputTokens ? roundUp(inputTokens, parallel) : parallel;
                ubatchSize = Math.min(ubatchSize, Math.max(minUbatchSize, roundDown(sequenceTokens, parallel)));
            }

            b.physicalMaxBatchSize(ubatchSize);
        }

        // llama.cpp lowers the physical batch to the logical batch
        if (logicalMaxBatchSize == null && ubatchSize > LLAMACPP_DEFAULT_BATCH_SIZE)
            b.logicalMaxBatchSize(ubatchSize);

        // Each parallel sequence holds the longest input.
        // Triton's llama.cpp backend also requires that each sequence holds a physical batch.
        // Limitation: llama-server rejects an input which fills its whole sequence, when it can split the input.
        // llama-server can split the input of a model with last-token pooling.
        // A truncated input fills the sequence when the model adds both a start and an end token.
        // So llama-server rejects each truncated input of such a model.
        if (contextSize == null)
            b.contextSize(Math.max(ubatchSize, inputTokens) * parallel);
    }

    /**
     * The most tokens of the prompt and of the image of an input, where imageTokens is 0 without a projector.
     * The prompt has the text, the fixed text of the template, and the start and end tokens.
     */
    private record InputLimits(int promptTokens, int imageTokens) { }

    /**
     * Returns max-tokens and image-max-tokens, with defaults for those which services.xml leaves out.
     * The default input fills the sequence of a given context size, so that a larger context gives longer inputs.
     * Without a context size, the default input has the default max-tokens, and an image of as many tokens.
     * A given physical or logical batch also limits the default input.
     * The prompt and the image share the input equally, but the image gets at least image-min-tokens and 256 tokens.
     */
    private InputLimits inputLimits(GgufEmbedderConfig withDefaults, int parallel) {
        boolean hasProjector = multimodalProjector.isPresent();
        int prompt = withDefaults.maxPromptTokens();
        int minImage = Math.max(MIN_DERIVED_IMAGE_TOKENS, withDefaults.imageMinTokens());
        // Limits an image like the prompt, since a projector's default maximum can be thousands of tokens per image
        int image = ! hasProjector ? 0 : imageMaxTokens != null ? imageMaxTokens : Math.max(prompt, minImage);
        if (maxPromptTokens != null && ( ! hasProjector || imageMaxTokens != null)) return new InputLimits(prompt, image);

        int markers = hasProjector ? IMAGE_MARKER_TOKEN_ALLOWANCE : 0;
        int room = inputRoom(parallel);
        int input = contextSize != null && contextSize > 0 ? room : Math.min(room, prompt + image + markers);
        int free = input - markers - (maxPromptTokens != null ? prompt : 0) - (imageMaxTokens != null ? image : 0);

        int fittedPrompt = prompt;
        int fittedImage = image;
        if (maxPromptTokens == null && hasProjector && imageMaxTokens == null) {
            fittedImage = Math.max(minImage, free / 2);
            fittedPrompt = free - fittedImage;
        }
        else if (maxPromptTokens == null) {
            fittedPrompt = free;
        }
        else {
            fittedImage = Math.max(minImage, free);
        }

        // Keeps the defaults when the room leaves no usable prompt.
        // Validation then rejects a given context size, since the defaults do not fit in its sequences.
        if (fittedPrompt < MIN_MAX_TOKENS) return new InputLimits(prompt, image);
        return new InputLimits(fittedPrompt, fittedImage);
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
        if (physicalMaxBatchSize != null && physicalMaxBatchSize > 0) room = Math.min(room, physicalMaxBatchSize);
        if (logicalMaxBatchSize != null && logicalMaxBatchSize > 0) room = Math.min(room, logicalMaxBatchSize);
        return room;
    }

    /**
     * Returns the most tokens which an input can have.
     * An input has the tokens of its text.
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
