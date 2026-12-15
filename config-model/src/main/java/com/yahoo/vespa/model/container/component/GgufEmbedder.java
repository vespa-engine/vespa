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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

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

    private final ApplicationContainerCluster cluster;
    private final ModelReference embeddingModel;
    private final Optional<ModelReference> multimodalProjector;
    private final Boolean imageFirst;
    private final Integer imageMinTokens;
    private final Integer imageMaxTokens;
    private final Integer maxPromptTokens;
    private final Boolean normalize;
    private final GgufEmbedderConfig.PoolingType.Enum poolingType;
    private final EmbedderPrependConfig prepend;
    private final List<PromptTemplate> promptTemplates;
    private final boolean chatTemplate;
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
        imageFirst = getChildValue(xml, "image-first").map(Boolean::parseBoolean).orElse(null);
        imageMinTokens = getChildValue(xml, "image-min-tokens").map(Integer::parseInt).orElse(null);
        imageMaxTokens = getChildValue(xml, "image-max-tokens").map(Integer::parseInt).orElse(null);
        maxPromptTokens = getChildValue(xml, "max-tokens").map(Integer::parseInt).orElse(null);
        normalize = getChildValue(xml, "normalize").map(Boolean::parseBoolean).orElse(null);
        poolingType = getChildValue(xml, "pooling-strategy")
                .map(value -> GgufEmbedderConfig.PoolingType.Enum.valueOf(value.toUpperCase(Locale.ROOT)))
                .orElse(null);
        prepend = parsePrependElement(xml);
        promptTemplates = parsePromptTemplates(xml);
        chatTemplate = XML.getChild(xml, "chat-template") != null;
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
        validatePromptOptions();

        cluster.registerMlModel(new GgufModelSpec(model.mlModelFile(), projector.map(Model::mlModelFile), llamacppModelOptions()));
    }

    // The config has the defaults of the options which services.xml leaves out.
    private LlamacppModelOptions llamacppModelOptions() {
        var builder = new GgufEmbedderConfig.Builder();
        getConfig(builder);
        return LlamacppModelOptions.of(new GgufEmbedderConfig(builder));
    }

    @Override
    public void getConfig(GgufEmbedderConfig.Builder b) {
        b.embeddingModel(embeddingModel);
        multimodalProjector.ifPresent(reference -> b.multimodalProjector(new GgufEmbedderConfig.MultimodalProjector.Builder().model(reference)));
        if (imageFirst != null) b.imageFirst(imageFirst);
        if (imageMinTokens != null) b.imageMinTokens(imageMinTokens);
        if (imageMaxTokens != null) b.imageMaxTokens(imageMaxTokens);
        if (maxPromptTokens != null) b.maxPromptTokens(maxPromptTokens);
        if (normalize != null) b.normalize(normalize);
        if (poolingType != null) b.poolingType(poolingType);
        if (prepend != null) prepend.applyTo(b::prependQuery, b::prependDocument);
        for (var template : promptTemplates)
            b.promptTemplate(new GgufEmbedderConfig.PromptTemplate.Builder().destination(template.destination())
                                                                             .template(template.template()));
        b.chatTemplate(chatTemplate);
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

    /** A prompt template for one destination, or for both. */
    private record PromptTemplate(GgufEmbedderConfig.PromptTemplate.Destination.Enum destination, String template,
                                  Set<Embedder.Modality> modalities) { }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_-]*)}");

    /**
     * Parses the prompt templates: a template with no child elements is for both destinations,
     * and one with query and document children has a template for each.
     */
    private static List<PromptTemplate> parsePromptTemplates(Element xml) {
        var templates = new ArrayList<PromptTemplate>();
        for (var element : XML.getChildren(xml, "prompt-template")) {
            var query = XML.getChild(element, "query");
            var document = XML.getChild(element, "document");
            if (query == null && document == null) {
                templates.add(promptTemplate(GgufEmbedderConfig.PromptTemplate.Destination.Enum.ALL, element.getTextContent()));
                continue;
            }
            var group = new ArrayList<PromptTemplate>();
            if (query != null) group.add(promptTemplate(GgufEmbedderConfig.PromptTemplate.Destination.Enum.QUERY, query.getTextContent()));
            if (document != null) group.add(promptTemplate(GgufEmbedderConfig.PromptTemplate.Destination.Enum.DOCUMENT, document.getTextContent()));
            if (group.size() == 2 && ! group.get(0).modalities().equals(group.get(1).modalities()))
                throw new IllegalArgumentException("The query and document templates of a <prompt-template> must have the same " +
                                                   "placeholders, but the query template has " + describe(group.get(0).modalities()) +
                                                   " and the document template has " + describe(group.get(1).modalities()));
            templates.addAll(group);
        }
        var seen = new HashSet<String>();
        for (var template : templates) {
            if ( ! seen.add(template.destination() + " " + template.modalities()))
                throw new IllegalArgumentException("There are two prompt templates for " + describe(template.modalities()) +
                                                   destinationText(template.destination()));
        }
        return templates;
    }

    private static PromptTemplate promptTemplate(GgufEmbedderConfig.PromptTemplate.Destination.Enum destination, String template) {
        var modalities = EnumSet.noneOf(Embedder.Modality.class);
        var matcher = PLACEHOLDER.matcher(template);
        while (matcher.find()) {
            var modality = switch (matcher.group(1)) {
                case "text" -> Embedder.Modality.TEXT;
                case "image" -> Embedder.Modality.IMAGE;
                default -> throw new IllegalArgumentException("Prompt template '" + template + "' has the unknown placeholder " +
                                                              matcher.group() + ": the placeholders are {text} and {image}");
            };
            if ( ! modalities.add(modality))
                throw new IllegalArgumentException("Prompt template '" + template + "' has the placeholder " + matcher.group() +
                                                   " more than once");
        }
        if (modalities.isEmpty())
            throw new IllegalArgumentException("Prompt template '" + template + "' has no placeholder: " +
                                               "it must have {text}, {image} or both");
        return new PromptTemplate(destination, template, modalities);
    }

    private void validatePromptOptions() {
        if (promptTemplates.isEmpty() && ! chatTemplate && systemPromptQuery == null && systemPromptDocument == null) return;
        if ( ! promptTemplates.isEmpty() && prepend != null)
            throw new IllegalArgumentException("A GGUF embedder cannot have both <prepend> and <prompt-template>: " +
                                               "put the prefix into the prompt templates");
        if ( ! promptTemplates.isEmpty() && imageFirst != null)
            throw new IllegalArgumentException("A GGUF embedder cannot have both <image-first> and <prompt-template>: " +
                                               "the position of {image} in the prompt templates sets the order");
        if ((systemPromptQuery != null || systemPromptDocument != null) && ! chatTemplate)
            throw new IllegalArgumentException("A GGUF embedder with <system-prompt> must have <chat-template/>, " +
                                               "since the system prompt is a message of the chat template");
        if (multimodalProjector.isEmpty()) {
            for (var template : promptTemplates)
                if (template.modalities().contains(Embedder.Modality.IMAGE))
                    throw new IllegalArgumentException("Prompt template '" + template.template() + "' has {image}, " +
                                                       "but the GGUF embedder has no <multimodal-projector>");
        }
    }

    /**
     * Returns the system prompt of a destination: the element's text if it has no query and document children,
     * since it is then for both destinations, or else the text of the destination's child.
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
        return modalities.size() == 2 ? "text and image" : modalities.iterator().next().name().toLowerCase(Locale.ROOT);
    }

    private static String destinationText(GgufEmbedderConfig.PromptTemplate.Destination.Enum destination) {
        return switch (destination) {
            case ALL -> "";
            case QUERY -> " queries";
            case DOCUMENT -> " documents";
        };
    }

}
