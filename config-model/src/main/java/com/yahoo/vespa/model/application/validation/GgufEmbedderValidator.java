// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.language.process.Embedder;
import com.yahoo.vespa.model.container.ContainerModelEvaluation;
import com.yahoo.vespa.model.container.component.GgufEmbedder;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.regex.Pattern;

import static com.yahoo.language.process.Embedder.Modality.IMAGE;
import static com.yahoo.language.process.Embedder.Modality.TEXT;

/**
 * Validates the options of GGUF embedders at deployment.
 * The checks read the generated {@link GgufEmbedderConfig}, for components of type gguf-embedder and of the class
 * {@link ai.vespa.embedding.GgufEmbedder}.
 *
 * @author ingridhabrekke
 * @author glebashnik
 */
public class GgufEmbedderValidator implements Validator {

    @Override
    public void validate(Validation.Context context) {
        var logger = context.deployState().getDeployLogger();
        context.model().getContainerClusters().forEach((__, cluster) -> {
            for (var component : cluster.getAllComponents()) {
                if ( ! ContainerModelEvaluation.GGUF_EMBEDDER_CLASS.equals(component.getClassId().getName())) continue;

                var config = context.model().getConfig(GgufEmbedderConfig.class, component.getConfigId());
                var embedder = "GGUF embedder '" + component.getComponentId() + "' in cluster '" + cluster.getName() + "'";

                if (config.multimodalProjector().size() > 1)
                    context.illegal(embedder + " takes at most one multimodal projector, but has " +
                                    config.multimodalProjector().size());
                boolean takesImages = ! config.multimodalProjector().isEmpty() && cluster.usesTritonForLlamacpp();
                invalidImageTokens(config).ifPresent(problem -> context.illegal(embedder + ": " + problem));
                tooSmallContext(config, takesImages).ifPresent(problem -> context.illegal(embedder + ": " + problem));

                for (var problem : invalidPromptOptions(config))
                    context.illegal(embedder + ": " + problem);

                unusedImageOptions(config).ifPresent(warning -> logger.logApplicationPackage(Level.WARNING, embedder + ": " + warning));

                inputsWithoutPromptTemplate(config, takesImages)
                        .ifPresent(warning -> logger.logApplicationPackage(Level.WARNING, embedder + " " + warning));

                for (var warning : indentedPromptText(config)) // A model's format rarely needs indentation, but may
                    logger.logApplicationPackage(Level.WARNING, embedder + ": " + warning);

                if ( ! cluster.usesTritonForLlamacpp()) {
                    // Only Triton's llama.cpp backend loads a projector
                    if ( ! config.multimodalProjector().isEmpty()) {
                        var availability = context.deployState().isHosted() ? "is not available for this cluster"
                                                                            : "is available only on Vespa Cloud";
                        logger.logApplicationPackage(Level.WARNING, embedder + " embeds text only: " +
                                                                    "image embedding with a multimodal projector " + availability);
                    }
                    continue;
                }

                for (var problem : unsupportedOptions(config))
                    context.illegal(embedder + " has options that Vespa Cloud does not support: " + problem);

                loweredImageTokens(config).ifPresent(warning -> logger.logApplicationPackage(Level.WARNING, embedder + ": " + warning));
            }
        });
    }

    /**
     * Returns the problem with the context size, or empty if each parallel sequence holds the longest input.
     * The longest input has an image only when the embedder takes images.
     */
    static Optional<String> tooSmallContext(GgufEmbedderConfig config, boolean takesImages) {
        if (config.contextSize() <= 0 || config.maxPromptTokens() <= 0) return Optional.empty();

        int parallel = Math.max(1, config.parallel());
        int sequenceTokens = config.contextSize() / parallel;
        int inputTokens = takesImages ? GgufEmbedder.maxInputTokens(config) : config.maxPromptTokens();
        if (sequenceTokens >= inputTokens) return Optional.empty();

        var input = inputTokens == config.maxPromptTokens()
                    ? "max-tokens " + config.maxPromptTokens()
                    : "the " + inputTokens + " tokens of an input with an image (max-tokens " + config.maxPromptTokens() +
                      ", image-max-tokens " + config.imageMaxTokens() +
                      " and up to " + GgufEmbedder.IMAGE_MARKER_TOKEN_ALLOWANCE + " image marker tokens)";
        return Optional.of("context-size " + config.contextSize() + " gives " + sequenceTokens + " per parallel sequence " +
                           "(parallel " + parallel + "), which is below " + input +
                           ": llama.cpp rejects an input which does not fit in its sequence");
    }

    /** Returns the problem with the image token options, or empty if there is none. */
    static Optional<String> invalidImageTokens(GgufEmbedderConfig config) {
        if (config.multimodalProjector().isEmpty()) return Optional.empty(); // The options have no effect

        // The config does not have the projector's default maximum, so only a maximum in the options can be checked
        if (config.imageMaxTokens() <= 0 || config.imageMinTokens() <= config.imageMaxTokens()) return Optional.empty();

        // llama.cpp fails to load a projector with a minimum above the maximum
        return Optional.of("image-min-tokens " + config.imageMinTokens() + " is above image-max-tokens " + config.imageMaxTokens());
    }

    /** Returns a warning about image options without a multimodal projector, or empty if there are none. */
    static Optional<String> unusedImageOptions(GgufEmbedderConfig config) {
        if ( ! config.multimodalProjector().isEmpty()) return Optional.empty();

        var options = new ArrayList<String>();
        if (config.imageMinTokens() != 0) options.add("image-min-tokens");
        if (config.imageMaxTokens() != 0) options.add("image-max-tokens");
        if (options.isEmpty()) return Optional.empty();

        return Optional.of(String.join(", ", options) + (options.size() == 1 ? " has" : " have") +
                           " no effect without a multimodal-projector");
    }

    /** Returns a warning if llama-server may use fewer image tokens than the options give, or empty if it uses them all. */
    static Optional<String> loweredImageTokens(GgufEmbedderConfig config) {
        if (config.multimodalProjector().isEmpty()) return Optional.empty();

        int ubatch = ubatch(config);
        boolean hasMaximum = config.imageMaxTokens() > 0;

        // llama-server lowers the image tokens only when the maximum is above its limits.
        // Without image-max-tokens, the projector's default maximum is unknown, but it is at least the minimum.
        int imageTokens = hasMaximum ? config.imageMaxTokens() : config.imageMinTokens();
        // llama-server caps the image at half of the micro-batch, to leave the other half to the text
        if (imageTokens <= ubatch / 2) return Optional.empty();

        // The config does not show the kind of model and projector, so either limit may not apply
        return Optional.of((hasMaximum ? "image-max-tokens " : "image-min-tokens ") + imageTokens +
                           " is above half of " + describeUbatch(config) +
                           ", so llama.cpp lowers it to " + ubatch / 2 +
                           " for a model which reads the prompt in one micro-batch, such as a non-causal model" +
                           (imageTokens > ubatch ? ", and to " + ubatch + " for a projector which needs non-causal attention" : ""));
    }

    private static final List<Set<Embedder.Modality>> MODALITY_COMBINATIONS = List.of(Set.of(TEXT), Set.of(IMAGE), Set.of(TEXT, IMAGE));

    /** Returns an error for each prompt option which {@link ai.vespa.embedding.GgufEmbedder} would reject or ignore. */
    static List<String> invalidPromptOptions(GgufEmbedderConfig config) {
        // A template for both destinations is in both lists, so its problems are found twice
        var problems = new LinkedHashSet<String>();
        var templates = new ArrayList<>(config.promptTemplateQuery());
        templates.addAll(config.promptTemplateDocument());

        for (var template : templates) {
            // ai.vespa.embedding.GgufEmbedder fails to construct with an invalid template
            var placeholderProblem = placeholderProblem(template);

            if (placeholderProblem.isPresent()) {
                problems.add(placeholderProblem.get());
                continue;
            }

            // Without a projector, ai.vespa.embedding.GgufEmbedder takes no images, so it never uses a template with {image}
            if (GgufEmbedder.modalitiesOf(template).contains(IMAGE) && config.multimodalProjector().isEmpty())
                problems.add("prompt template '" + template + "' has {image}, but there is no <multimodal-projector>");
        }

        // ai.vespa.embedding.GgufEmbedder fails to construct with more than one template for the same destination and modalities
        for (var modalities : MODALITY_COMBINATIONS) {
            var queryTemplates = validTemplates(config.promptTemplateQuery(), modalities);
            var documentTemplates = validTemplates(config.promptTemplateDocument(), modalities);
            boolean repeatedForQueries = queryTemplates.size() > 1;
            boolean repeatedForDocuments = documentTemplates.size() > 1;
            if ( ! repeatedForQueries && ! repeatedForDocuments) continue;

            // A template in both lists is likely a <prompt-template> for both destinations, which is easy to overlook
            boolean inBothLists = queryTemplates.stream().anyMatch(documentTemplates::contains);
            problems.add("there is more than one prompt template for " + inputs(modalities, repeatedForQueries, repeatedForDocuments) +
                         (inBothLists ? ": a <prompt-template> without <query> and <document> is for both queries and documents" : ""));
        }

        // Only the chat template has a system message, so ai.vespa.embedding.GgufEmbedder ignores a system prompt without it
        if ( ! config.applyChatTemplate() && ( ! config.systemPromptQuery().isEmpty() || ! config.systemPromptDocument().isEmpty()))
            problems.add("<system-prompt> needs <apply-chat-template>true</apply-chat-template>, " +
                         "since the system prompt is a message of the chat template");

        return List.copyOf(problems);
    }

    /** Returns the problem with the placeholders of a prompt template, or empty if they are valid. */
    private static Optional<String> placeholderProblem(String template) {
        var placeholders = EnumSet.noneOf(Embedder.Modality.class);
        var matcher = GgufEmbedder.PLACEHOLDER.matcher(template);

        while (matcher.find()) {
            var placeholder = switch (matcher.group(1)) {
                case "text" -> TEXT;
                case "image" -> IMAGE;
                default -> null;
            };

            if (placeholder == null)
                return Optional.of("prompt template '" + template + "' has the unknown placeholder " + matcher.group() +
                                   ": the placeholders are {text} and {image}");

            if ( ! placeholders.add(placeholder))
                return Optional.of("prompt template '" + template + "' has the placeholder " + matcher.group() + " more than once");
        }

        if (placeholders.isEmpty())
            return Optional.of("prompt template '" + template + "' has no placeholder: it must have {text}, {image} or both");

        return Optional.empty();
    }

    /** Returns the templates with valid placeholders for exactly these modalities. */
    private static List<String> validTemplates(List<String> templates, Set<Embedder.Modality> modalities) {
        return templates.stream()
                        .filter(template -> placeholderProblem(template).isEmpty()) // An invalid template has its own problem
                        .filter(template -> GgufEmbedder.modalitiesOf(template).equals(modalities))
                        .toList();
    }

    /** Returns a warning about the inputs which the prompt templates leave out, or empty if they leave out none. */
    static Optional<String> inputsWithoutPromptTemplate(GgufEmbedderConfig config, boolean takesImages) {
        if ( ! hasPromptTemplates(config)) return Optional.empty();

        var modalityCombinations = takesImages ? MODALITY_COMBINATIONS : List.of(Set.of(TEXT));
        var uncovered = new ArrayList<String>();
        for (var modalities : modalityCombinations) {
            boolean forQueries = hasTemplate(config.promptTemplateQuery(), modalities);
            boolean forDocuments = hasTemplate(config.promptTemplateDocument(), modalities);
            if ( ! forQueries || ! forDocuments) uncovered.add(inputs(modalities, ! forQueries, ! forDocuments));
        }

        if (uncovered.isEmpty()) return Optional.empty();

        return Optional.of("has no prompt template for " + String.join(", ", uncovered) +
                           ", so these inputs are embedded as they are" +
                           (config.applyChatTemplate() ? ", inside the chat template. " : ". ") +
                           "A template is used only for inputs with exactly its placeholders: " +
                           "one with {text} and {image} is not used for text alone. " +
                           "To embed such inputs as they are on purpose, add a template with only the placeholders, such as {text}");
    }

    /** Returns a warning for each prompt template and system prompt with a line break followed by spaces or tabs. */
    static List<String> indentedPromptText(GgufEmbedderConfig config) {
        var warnings = new ArrayList<String>();

        // A text in both the query and the document options is likely written once for both, so it gives one warning
        for (var template : config.promptTemplateQuery()) {
            if ( ! hasIndentedLine(template)) continue;
            boolean forDocuments = config.promptTemplateDocument().contains(template);
            warnings.add(indentedTextWarning(forDocuments ? "<prompt-template>" : "<prompt-template> for queries", template));
        }
        for (var template : config.promptTemplateDocument()) {
            if (hasIndentedLine(template) && ! config.promptTemplateQuery().contains(template))
                warnings.add(indentedTextWarning("<prompt-template> for documents", template));
        }

        if (config.systemPromptQuery().equals(config.systemPromptDocument())) {
            if (hasIndentedLine(config.systemPromptQuery()))
                warnings.add(indentedTextWarning("<system-prompt>", config.systemPromptQuery()));
        } else {
            if (hasIndentedLine(config.systemPromptQuery()))
                warnings.add(indentedTextWarning("<system-prompt> for queries", config.systemPromptQuery()));
            if (hasIndentedLine(config.systemPromptDocument()))
                warnings.add(indentedTextWarning("<system-prompt> for documents", config.systemPromptDocument()));
        }

        return warnings;
    }

    private static final Pattern INDENTED_LINE = Pattern.compile("\\n[ \\t]");

    private static boolean hasIndentedLine(String text) {
        return INDENTED_LINE.matcher(text).find();
    }

    private static String indentedTextWarning(String element, String text) {
        var visible = text.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t");
        return element + " '" + visible + "' has a line break followed by indentation. The text goes to the model " +
               "as it is written, with its line breaks and indentation. If these come from the XML formatting, " +
               "write the text on one line, or in CDATA without indentation";
    }

    private static boolean hasPromptTemplates(GgufEmbedderConfig config) {
        return ! config.promptTemplateQuery().isEmpty() || ! config.promptTemplateDocument().isEmpty();
    }

    private static boolean hasTemplate(List<String> templates, Set<Embedder.Modality> modalities) {
        return templates.stream().anyMatch(template -> GgufEmbedder.modalitiesOf(template).equals(modalities));
    }

    /** Returns a description of inputs of the modalities, such as "text queries", or "text inputs" for both destinations. */
    private static String inputs(Set<Embedder.Modality> modalities, boolean queries, boolean documents) {
        var kind = modalities.size() == 2 ? "text and image" : modalities.contains(TEXT) ? "text" : "image";
        return kind + (queries && documents ? " inputs" : queries ? " queries" : " documents");
    }

    /** Returns a problem for each option which Triton's llama.cpp backend does not support. */
    static List<String> unsupportedOptions(GgufEmbedderConfig config) {
        var problems = new ArrayList<String>();

        if (config.poolingType() == GgufEmbedderConfig.PoolingType.Enum.NONE)
            problems.add("pooling-strategy none: Vespa Cloud returns only pooled embeddings. " +
                         "Set a pooling strategy, or leave it out for a model that has one");

        int parallel = config.parallel();
        if (parallel < 1) {
            problems.add("parallel " + parallel + " is below 1");
            return problems;
        }

        int ubatch = ubatch(config);
        var ubatchSource = describeUbatch(config);
        // The backend runs parallel model instances, each with contextSize / parallel of the context
        if (config.contextSize() > 0 && config.contextSize() / parallel < ubatch)
            problems.add("context-size " + config.contextSize() + " gives " + config.contextSize() / parallel +
                         " per parallel sequence (parallel " + parallel + "), which is below " + ubatchSource +
                         ": each sequence must hold a whole input");
        if (ubatch % parallel != 0)
            problems.add("parallel " + parallel + " must divide " + ubatchSource);

        return problems;
    }

    private static int ubatch(GgufEmbedderConfig config) {
        return config.physicalMaxBatchSize() > 0 ? config.physicalMaxBatchSize() : GgufEmbedder.LLAMACPP_DEFAULT_UBATCH_SIZE;
    }

    private static String describeUbatch(GgufEmbedderConfig config) {
        return (config.physicalMaxBatchSize() > 0 ? "physical-max-batch-size " : "llama.cpp's default physical-max-batch-size ") +
               ubatch(config);
    }

}
