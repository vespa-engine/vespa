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
 * Fails the deployment if a GGUF embedder has more than one multimodal projector, or image token options
 * with which llama.cpp would fail to load the projector.
 * Also fails it if a GGUF embedder that runs in Triton has options that Triton's llama.cpp backend does not accept.
 * Without this check, the GGUF embedder would fail later, when it loads the model or embeds.
 * Warns about image options without effect: without a multimodal projector, and in a cluster that does not
 * run GGUF embedders in Triton, since only Triton's llama.cpp backend loads a projector.
 * Also warns about image token options that llama-server may lower.
 * Validates the generated GgufEmbedderConfig, so that it covers embedders declared with type="gguf-embedder"
 * as well as those declared with the GgufEmbedder class.
 * The messages name the options by the elements of type="gguf-embedder" in services.xml.
 * They name Vespa Cloud instead of Triton, since application owners do not configure Triton.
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
     * Returns why the image token options of a GGUF embedder with a multimodal projector are invalid,
     * empty if they are valid or have no effect.
     * llama.cpp fails to load a multimodal projector with a minimum above the maximum.
     * The config does not have the projector's default maximum, so the check needs a maximum in the options.
     */
    static Optional<String> invalidImageTokens(GgufEmbedderConfig config) {
        if (config.multimodalProjector().isEmpty()) return Optional.empty();
        if (config.imageMaxTokens() <= 0 || config.imageMinTokens() <= config.imageMaxTokens()) return Optional.empty();

        return Optional.of("image-min-tokens " + config.imageMinTokens() + " is above image-max-tokens " + config.imageMaxTokens());
    }

    /**
     * Image options have no effect without a multimodal projector.
     * Returns the image options that the config gives without a projector, empty if it gives none.
     * The config does not tell whether image-first is given as false, so the check covers it only when it is true.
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
     * Returns why llama-server may use fewer image tokens than the options give, empty if it uses them.
     * llama-server lowers the image tokens without an error: to half the micro-batch for a model which reads
     * the prompt in one micro-batch, such as a non-causal model, and to the micro-batch for a projector which
     * needs non-causal attention.
     * llama-server compares the maximum with these limits, and lowers the minimum together with the maximum.
     * The config does not have the projector's default maximum, so the check takes it to be at least the minimum.
     * This is a warning, since the config does not tell which kind of model and projector it has.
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
     * Returns why the llama.cpp backend of Triton would refuse the options, empty if it accepts them.
     * A GGUF embedder in Triton runs parallel model instances, each with contextSize / parallel of the context.
     * Triton's llama.cpp backend refuses an embedding model whose context per instance is smaller than the
     * micro-batch, or whose instance count does not divide the micro-batch.
     * On a host with several GPUs, Triton runs parallel instances per GPU, which this check does not cover.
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
