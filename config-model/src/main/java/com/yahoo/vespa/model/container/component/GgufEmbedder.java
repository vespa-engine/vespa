// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.component;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.config.ModelReference;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.language.process.Embedder;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;
import com.yahoo.vespa.model.container.ml.GgufEmbedderSpec;
import com.yahoo.vespa.model.container.ml.GgufMetadata;
import com.yahoo.vespa.model.container.ml.GgufMetadataLookup;
import org.w3c.dom.Element;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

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
        parallel = getChildValue(xml, "parallel").map(Integer::parseInt).orElse(null);
        contextSize = getChildValue(xml, "context-size").map(Integer::parseInt).orElse(null);
        logicalMaxBatchSize = getChildValue(xml, "logical-max-batch-size").map(Integer::parseInt).orElse(null);
        physicalMaxBatchSize = getChildValue(xml, "physical-max-batch-size").map(Integer::parseInt).orElse(null);
        gpuLayers = getChildValue(xml, "gpu-layers").map(Integer::parseInt).orElse(null);
        seed = getChildValue(xml, "seed").map(Integer::parseInt).orElse(null);
        threads = getChildValue(xml, "threads").map(Double::parseDouble).orElse(null);
        batchThreads = getChildValue(xml, "batch-threads").map(Double::parseDouble).orElse(null);

        // Looks up the metadata only for {@code MlModelRegistry}, the only user of the metadata.
        // A lookup for a model at a URL costs a request.
        var metadata = cluster.usesMlModelRegistry() ? GgufMetadataLookup.lookUp(state, model.mlModelFile()) : Optional.<GgufMetadata>empty();
        cluster.registerMlModel(new GgufEmbedderSpec(model.mlModelFile(), projector.map(Model::mlModelFile), config(), metadata));
    }

    // The config has the defaults of the options which services.xml leaves out.
    private GgufEmbedderConfig config() {
        var builder = new GgufEmbedderConfig.Builder();
        getConfig(builder);
        return new GgufEmbedderConfig(builder);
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

}
