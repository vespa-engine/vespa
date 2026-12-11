// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.config.application.api.FileRegistry;
import com.yahoo.config.model.api.MlModelSizeProvider;
import com.yahoo.config.model.api.OnnxMemoryStats;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static com.yahoo.yolean.Exceptions.uncheck;

/**
 * The machine learning models of a container cluster.
 * Estimates the inference memory of the models, which is the memory that their runtimes use outside the JVM heap.
 *
 * @author glebashnik
 */
public class MlModelRegistry {

    private final Optional<MlModelSizeProvider> sizeProvider;
    private final ApplicationPackage applicationPackage;
    private final FileRegistry fileRegistry;
    private final ApplicationContainerCluster cluster;
    private final List<MlModelSpec> specs = new ArrayList<>();
    private final Map<String, MlModelFileProperties> fileProperties = new HashMap<>();

    // The registry is part of the model, and a {@code DeployState} holds the previous model.
    // Keeping only these parts of the {@code DeployState} lets the previous model be garbage collected.
    public MlModelRegistry(DeployState state, ApplicationContainerCluster cluster) {
        this.sizeProvider = state.mlModelSizeProvider();
        this.applicationPackage = state.getApplicationPackage();
        this.fileRegistry = state.getFileRegistry();
        this.cluster = cluster;
    }

    /**
     * Registers the model of the given spec, which a component of the cluster uses.
     * Registers nothing when the registry has no {@link MlModelSizeProvider}.
     */
    public void register(MlModelSpec spec) {
        // Without an {@code MlModelSizeProvider}, the sizes of all model files are unknown.
        // The registry then counts no models, rather than a default size for every file.
        if (sizeProvider.isEmpty()) return;

        // An {@code MlModelSizeProvider} may store sizes in the application package, which the config server writes to ZooKeeper after it builds the model.
        // The registry gets the properties of the files here, so that every size lookup happens while the config server builds the model.
        for (var file : spec.files())
            fileProperties.computeIfAbsent(file.id(), __ -> new MlModelFileProperties(sizeInBytes(file), fileIdentity(file), memoryStats(file)));
        specs.add(spec);
    }

    /**
     * Returns one registered spec for each copy of a model which the cluster loads:
     * one for all components which share a copy, and one for each other component.
     */
    public List<MlModelSpec> specsOfLoadedCopies() {
        var sharedCopies = new HashSet<>();
        return specs.stream()
                    .filter(spec -> ! spec.isSharedBetweenComponents(cluster) || sharedCopies.add(specIdentity(spec)))
                    .toList();
    }

    /** Returns the estimated inference memory of the models which the cluster loads, in bytes. */
    public long estimatedInferenceMemoryInBytes() {
        return specsOfLoadedCopies().stream().mapToLong(this::estimatedInferenceMemoryInBytes).sum();
    }

    /** Returns the estimated inference memory of one copy of the model of the given registered spec in the cluster, in bytes. */
    public long estimatedInferenceMemoryInBytes(MlModelSpec spec) {
        return spec.estimatedInferenceMemoryInBytes(cluster, this::properties);
    }

    /** Returns the loaded files of the given registered spec whose size the estimate needs but does not know, so that it uses a default size for them. */
    public List<MlModelFile> filesOfUnknownSize(MlModelSpec spec) {
        return spec.filesOfUnknownSize(cluster, this::properties);
    }

    /** Returns the identities of the files of the given registered spec which the cluster loads. */
    public List<String> fileIdentities(MlModelSpec spec) {
        return spec.loadedFiles(cluster).stream().map(file -> properties(file).identity()).toList();
    }

    /** Returns the identity of the given registered spec in the cluster, see {@link MlModelSpec#identity}. */
    public Record specIdentity(MlModelSpec spec) {
        return spec.identity(cluster, this::properties);
    }

    private MlModelFileProperties properties(MlModelFile file) {
        return fileProperties.get(file.id());
    }

    // A model file is never empty, so a size of 0 is not the real size of the file, and counts as unknown.
    private OptionalLong sizeInBytes(MlModelFile file) {
        var size = providedSizeInBytes(file);
        return size.isPresent() && size.getAsLong() > 0 ? size : OptionalLong.empty();
    }

    private OptionalLong providedSizeInBytes(MlModelFile file) {
        if (file.url().isPresent()) return sizeProvider.get().sizeInBytes(applicationPackage, file.url().get());
        return sizeProvider.get().sizeInBytes(applicationPackage, file.file().get());
    }

    // The file registry has the file references also in the build from ZooKeeper.
    private String fileIdentity(MlModelFile file) {
        if (file.url().isPresent()) return file.url().get().toString();
        return fileRegistry.addFile(file.file().get().getPath().getRelative()).value();
    }

    private Optional<OnnxMemoryStats> memoryStats(MlModelFile file) {
        if (file.url().isPresent()) return Optional.empty();

        var statsFile = applicationPackage.getFile(OnnxMemoryStats.memoryStatsFilePath(file.file().get().getPath()));
        if ( ! statsFile.exists()) return Optional.empty();
        return Optional.of(uncheck(() -> OnnxMemoryStats.fromJson(statsFile)));
    }

}
