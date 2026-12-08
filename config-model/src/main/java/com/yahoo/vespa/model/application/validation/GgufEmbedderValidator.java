// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.vespa.model.container.ContainerModelEvaluation;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;

/**
 * Validates the options of GGUF embedders.
 * Fails the deployment for:
 * - more than one multimodal projector
 * - image-min-tokens above image-max-tokens, since llama.cpp then fails to load the projector
 * - options which Triton's llama.cpp backend does not accept, for a GGUF embedder in Triton
 * Without these checks, the GGUF embedder would fail later, when it loads the model or embeds.
 * Warns about:
 * - image options without a projector, since they have no effect
 * - a projector in a cluster which does not run GGUF embedders in Triton, since only Triton's llama.cpp backend
 *   loads a projector
 * - image token options which llama-server may lower
 * Validates the generated GgufEmbedderConfig, so that it covers embedders declared with type="gguf-embedder"
 * as well as those declared with the GgufEmbedder class.
 * The messages name the options by the elements of type="gguf-embedder" in services.xml.
 * The messages name Vespa Cloud instead of Triton, since application owners do not configure Triton.
 *
 * @author ingridhabrekke
 * @author glebashnik
 */
public class GgufEmbedderValidator implements Validator {

    // llama.cpp's micro-batch size when none is given.
    private static final int LLAMACPP_DEFAULT_UBATCH = 512;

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
                invalidImageTokens(config).ifPresent(problem -> context.illegal(embedder + ": " + problem));
                unusedImageOptions(config).ifPresent(warning -> logger.logApplicationPackage(Level.WARNING, embedder + ": " + warning));

                if ( ! cluster.usesTritonForLlamacpp()) {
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
     * Returns the problem with the image token options, or empty if there is none.
     * llama.cpp fails to load a multimodal projector with a minimum above the maximum.
     * Without a projector, the options have no effect, and this method returns empty.
     * The config does not have the projector's default maximum, so the check needs a maximum in the options.
     */
    static Optional<String> invalidImageTokens(GgufEmbedderConfig config) {
        if (config.multimodalProjector().isEmpty()) return Optional.empty();
        if (config.imageMaxTokens() <= 0 || config.imageMinTokens() <= config.imageMaxTokens()) return Optional.empty();

        return Optional.of("image-min-tokens " + config.imageMinTokens() + " is above image-max-tokens " + config.imageMaxTokens());
    }

    /**
     * Returns a warning about the image options of a config without a multimodal projector, or empty if it has none.
     * Image options have no effect without a projector.
     * image-first is false by default, and the config cannot show an explicit false.
     * So the check covers image-first only when it is true.
     */
    static Optional<String> unusedImageOptions(GgufEmbedderConfig config) {
        if ( ! config.multimodalProjector().isEmpty()) return Optional.empty();

        var options = new ArrayList<String>();
        if (config.imageFirst()) options.add("image-first");
        if (config.imageMinTokens() != 0) options.add("image-min-tokens");
        if (config.imageMaxTokens() != 0) options.add("image-max-tokens");
        if (options.isEmpty()) return Optional.empty();

        return Optional.of(String.join(", ", options) + (options.size() == 1 ? " has" : " have") +
                           " no effect without a multimodal-projector");
    }

    /**
     * Returns a warning if llama-server may use fewer image tokens than the options give, or empty if it uses them all.
     * llama-server lowers the image tokens without an error:
     * - to half the micro-batch, for a model which reads the prompt in one micro-batch, such as a non-causal model
     * - to the micro-batch, for a projector which needs non-causal attention
     * llama-server compares the maximum with these limits, and lowers the minimum together with the maximum.
     * The config does not have the projector's default maximum, so the check takes it to be at least the minimum.
     * The config does not show the kind of model and projector, so this is a warning and not an error.
     */
    static Optional<String> loweredImageTokens(GgufEmbedderConfig config) {
        if (config.multimodalProjector().isEmpty()) return Optional.empty();

        int ubatch = ubatch(config);
        boolean hasMaximum = config.imageMaxTokens() > 0;
        int imageTokens = hasMaximum ? config.imageMaxTokens() : config.imageMinTokens();
        if (imageTokens <= ubatch / 2) return Optional.empty();

        return Optional.of((hasMaximum ? "image-max-tokens " : "image-min-tokens ") + imageTokens +
                           " is above half of " + describeUbatch(config) +
                           ", so llama.cpp lowers it to " + ubatch / 2 +
                           " for a model which reads the prompt in one micro-batch, such as a non-causal model" +
                           (imageTokens > ubatch ? ", and to " + ubatch + " for a projector which needs non-causal attention" : ""));
    }

    /**
     * Returns the problems with the options of a GGUF embedder in Triton, or empty if there are none.
     * A GGUF embedder in Triton runs parallel model instances, each with contextSize / parallel of the context.
     * Triton's llama.cpp backend refuses an embedding model in these cases:
     * - the context per instance is smaller than the micro-batch
     * - the instance count does not divide the micro-batch
     * The backend also returns only pooled embeddings, so pooling type NONE does not work.
     */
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
        if (config.contextSize() > 0 && config.contextSize() / parallel < ubatch)
            problems.add("context-size " + config.contextSize() + " gives " + config.contextSize() / parallel +
                         " per parallel sequence (parallel " + parallel + "), which is below " + ubatchSource +
                         ": each sequence must hold a whole input");
        if (ubatch % parallel != 0)
            problems.add("parallel " + parallel + " must divide " + ubatchSource);
        return problems;
    }

    private static int ubatch(GgufEmbedderConfig config) {
        return config.physicalMaxBatchSize() > 0 ? config.physicalMaxBatchSize() : LLAMACPP_DEFAULT_UBATCH;
    }

    private static String describeUbatch(GgufEmbedderConfig config) {
        return (config.physicalMaxBatchSize() > 0 ? "physical-max-batch-size " : "llama.cpp's default physical-max-batch-size ") +
               ubatch(config);
    }

}
