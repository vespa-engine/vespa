// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.component;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.config.ModelReference;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.language.process.Embedder;
import com.yahoo.text.XML;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;
import com.yahoo.vespa.model.container.ml.GgufEmbedderSpec;
import com.yahoo.vespa.model.container.ml.GgufMetadata;
import com.yahoo.vespa.model.container.ml.GgufMetadataLookup;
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
     * The default max-tokens without a projector, so that an input and one spare token fill 512 tokens per sequence.
     * llama.cpp rounds the context of each sequence up to a multiple of 256 tokens.
     */
    private static final int DEFAULT_MAX_PROMPT_TOKENS_WITHOUT_PROJECTOR = 511;

    /**
     * The default max-tokens with a projector, as in the Hugging Face embedder.
     * An input then also holds an image, so it exceeds 512 tokens anyway.
     */
    private static final int DEFAULT_MAX_PROMPT_TOKENS_WITH_PROJECTOR = 512;

    /** The default image-max-tokens, the same as the default max-tokens with a projector. */
    private static final int DEFAULT_IMAGE_MAX_TOKENS = 512;

    /** llama.cpp's default physical batch size (ubatch-size). */
    private static final int LLAMACPP_DEFAULT_UBATCH_SIZE = 512;

    /** llama.cpp's default logical batch size (batch-size). */
    private static final int LLAMACPP_DEFAULT_BATCH_SIZE = 2048;

    /**
     * Room for the tokens which llama.cpp adds to an image beyond image-max-tokens.
     * Most projectors put a few marker tokens around an image, such as the two of Qwen-VL.
     * Pixtral puts a break token between rows of image patches.
     * A Pixtral projector with a longest edge limits the rows, such as to 40 for Nemotron 3.5 Embed.
     * Other Pixtral projectors can give a very tall image more break tokens than this room.
     * Projectors which slice an image put markers around each slice, and can need more room.
     */
    private static final int IMAGE_EXTRA_TOKEN_ALLOWANCE = 64;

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
    private final Double threads;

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
        threads = getChildValue(xml, "threads").map(Double::parseDouble).orElse(null);

        // Looks up the metadata only for {@code MlModelRegistry}, the only user of the metadata.
        // A lookup for a model at a URL costs a request.
        var metadata = cluster.usesMlModelRegistry() ? GgufMetadataLookup.lookUp(state, model.mlModelFile()) : Optional.<GgufMetadata>empty();
        cluster.registerMlModel(new GgufEmbedderSpec(model.mlModelFile(), projector.map(Model::mlModelFile), config(), metadata));
    }

    // The config has the derived sizes and the defaults of the options which services.xml leaves out.
    private GgufEmbedderConfig config() {
        var builder = new GgufEmbedderConfig.Builder();
        getConfig(builder);
        return new GgufEmbedderConfig(builder);
    }

    /**
     * Fills in the default token limits.
     * Derives llama.cpp's context and batch sizes from the token limits and parallel.
     * Without a context size, llama.cpp sizes the KV cache for the trained context of the model.
     * The KV cache can then take gigabytes.
     */
    @Override
    public void getConfig(GgufEmbedderConfig.Builder b) {
        setGivenOptions(b);
        var withDefaults = new GgufEmbedderConfig(setGivenOptions(new GgufEmbedderConfig.Builder()));
        int sequences = Math.max(1, withDefaults.parallel());
        boolean hasProjector = multimodalProjector.isPresent();

        int promptTokens = maxPromptTokens != null ? maxPromptTokens
                           : hasProjector ? DEFAULT_MAX_PROMPT_TOKENS_WITH_PROJECTOR
                           : DEFAULT_MAX_PROMPT_TOKENS_WITHOUT_PROJECTOR;
        // The batch and context sizes below reserve image-max-tokens tokens for each image.
        // A projector may allow thousands of tokens per image, so the default image-max-tokens is lower.
        // Only projectors with dynamic resolution apply image-max-tokens.
        // Other projectors can give an image more tokens than image-max-tokens.
        // The image then does not fit the reserved tokens.
        int imageTokens = ! hasProjector ? 0
                          : imageMaxTokens != null ? imageMaxTokens
                          : Math.max(DEFAULT_IMAGE_MAX_TOKENS, withDefaults.imageMinTokens());
        if (maxPromptTokens == null) b.maxPromptTokens(promptTokens);
        if (hasProjector && imageMaxTokens == null) b.imageMaxTokens(imageTokens);
        int inputTokens = hasProjector ? promptTokens + imageTokens + IMAGE_EXTRA_TOKEN_ALLOWANCE : promptTokens;

        // llama-server splits an input over batches only for some pooling types, so the physical batch must hold a whole input.
        // For some models, llama-server lowers image-max-tokens to half the physical batch.
        // So the physical batch holds twice the image tokens.
        // llama-server can abort when parallel does not divide the physical batch.
        int ubatchSize = roundUp(Math.max(LLAMACPP_DEFAULT_UBATCH_SIZE, Math.max(inputTokens, 2 * imageTokens)), sequences);
        b.physicalMaxBatchSize(ubatchSize);

        // llama.cpp caps the physical batch at the logical batch.
        if (ubatchSize > LLAMACPP_DEFAULT_BATCH_SIZE) b.logicalMaxBatchSize(ubatchSize);

        // Each sequence holds the longest input and one spare token.
        // For some pooling types, such as last-token, llama-server rejects an input which fills its whole sequence.
        // Triton's llama.cpp backend refuses a sequence which holds less than a physical batch.
        b.contextSize(Math.max(ubatchSize, inputTokens + 1) * sequences);
    }

    private static int roundUp(int value, int multiple) {
        return (value + multiple - 1) / multiple * multiple;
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
        // Embeddings run on the batch threads, since llama.cpp uses them for any batch of more than one token
        if (threads != null) b.threads(threads).batchThreads(threads);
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
