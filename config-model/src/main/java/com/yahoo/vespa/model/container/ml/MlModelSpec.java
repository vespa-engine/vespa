// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.vespa.model.container.ApplicationContainerCluster;

import java.util.List;
import java.util.function.Function;

/**
 * Specifies a machine learning model which a runtime of a container cluster loads: its files and the options of the runtime.
 * Each kind of spec holds the options of its own runtime, if any, and states how that runtime loads and shares the model.
 *
 * @author glebashnik
 */
public sealed interface MlModelSpec permits OnnxModelSpec, GgufEmbedderSpec, LocalLLMSpec {

    /** Returns the redacted id of the main file of this model, which names the model in messages, see {@link MlModelFile#redactedId()}. */
    String redactedId();

    /** Returns all files of this model. */
    List<MlModelFile> files();

    /** Returns the files of this model which the runtime loads in the given cluster. */
    List<MlModelFile> loadedFiles(ApplicationContainerCluster cluster);

    /**
     * Returns whether the runtime in the given cluster loads one copy for all specs with equal identities,
     * instead of one copy for each component.
     */
    boolean isSharedBetweenComponents(ApplicationContainerCluster cluster);

    /**
     * Returns the identity of this model in the given cluster: the identities of its loaded files and the options of its runtime.
     * Two specs have equal identities when they are of the same kind, with the same loaded files and the same runtime options.
     * The runtime loads identical copies for specs with equal identities.
     */
    Record identity(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties);

    /** Returns the estimated inference memory of one copy of this model in the given cluster, in bytes. */
    long estimatedInferenceMemoryInBytes(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties);

    /** Returns the loaded files whose size the estimate needs but does not know, so that it uses a default size for them. */
    List<MlModelFile> filesOfUnknownSize(ApplicationContainerCluster cluster, Function<MlModelFile, MlModelFileProperties> properties);

    /**
     * Returns the files whose metadata the estimate needs but does not know.
     * The estimate leaves out the memory which depends on the unknown metadata.
     */
    List<MlModelFile> filesOfUnknownMetadata();

}
