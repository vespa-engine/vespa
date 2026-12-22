// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.config.model.api.MlModelSizeProvider;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.io.IOUtils;
import com.yahoo.path.Path;
import com.yahoo.slime.ArrayTraverser;
import com.yahoo.slime.Inspector;
import com.yahoo.slime.Slime;
import com.yahoo.slime.SlimeUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static com.yahoo.yolean.Exceptions.uncheck;

/**
 * Looks up the GGUF metadata of model files, and stores it in the application package.
 *
 * The stored metadata gives every build of the package the same metadata.
 * The build from ZooKeeper at activation has no model files, and uses the stored metadata.
 *
 * @author glebashnik
 */
public final class GgufMetadataLookup {

    static final Path STORED_METADATA_PATH = ApplicationPackage.MODELS_GENERATED_REPLICATED_DIR.append("gguf-metadata.json");

    // Enough for the files of llama.cpp's converters, which write the metadata of the estimate within the first kilobytes.
    // A file with its tokens before that metadata gets unknown metadata.
    static final int READ_LENGTH = 64 * 1024;

    private GgufMetadataLookup() {}

    /**
     * Returns the GGUF metadata of the given model file, or empty if it is unknown.
     * Returns empty without an {@link MlModelSizeProvider}, so that the estimate then uses nothing from the model files.
     * The sizes of the files are unknown then too.
     */
    public static Optional<GgufMetadata> lookUp(DeployState state, MlModelFile file) {
        return state.mlModelSizeProvider().flatMap(provider -> lookUp(state.getApplicationPackage(), provider, file));
    }

    static Optional<GgufMetadata> lookUp(ApplicationPackage applicationPackage, MlModelSizeProvider provider, MlModelFile file) {
        var storedMetadata = readStoredMetadata(applicationPackage);
        if (storedMetadata.containsKey(file.id())) return storedMetadata.get(file.id());
        if ( ! canStoreMetadata(applicationPackage)) return Optional.empty();

        var metadata = metadataBytes(applicationPackage, provider, file)
                .flatMap(bytes -> uncheck(() -> GgufMetadata.read(new ByteArrayInputStream(bytes))));
        // Unknown metadata is stored too, so that later builds of the same package do not read the file again.
        storedMetadata.put(file.id(), metadata);
        storeMetadata(applicationPackage, storedMetadata);
        return metadata;
    }

    // Reads the first bytes of the file, since a GGUF file starts with its metadata.
    // Prefers the URL to a file in the application package, since runtimes load a model from its URL.
    private static Optional<byte[]> metadataBytes(ApplicationPackage applicationPackage, MlModelSizeProvider provider, MlModelFile file) {
        if (file.url().isPresent()) return provider.readBytes(applicationPackage, file.url().get(), 0, READ_LENGTH);

        var packageFile = file.file().get();
        if ( ! packageFile.exists()) return Optional.empty();
        return Optional.of(uncheck(() -> metadataBytes(packageFile)));
    }

    private static byte[] metadataBytes(ApplicationFile file) throws IOException {
        try (var in = file.createInputStream()) {
            return in.readNBytes(READ_LENGTH);
        }
    }

    private static Map<String, Optional<GgufMetadata>> readStoredMetadata(ApplicationPackage applicationPackage) {
        var metadata = new LinkedHashMap<String, Optional<GgufMetadata>>();
        var file = applicationPackage.getFile(STORED_METADATA_PATH);
        if ( ! file.exists()) return metadata;

        var root = SlimeUtils.jsonToSlime(uncheck(() -> IOUtils.readAll(file.createReader()))).get();
        root.field("files").traverse((ArrayTraverser) (__, entry) -> metadata.put(entry.field("file").asString(), metadataOf(entry)));
        return metadata;
    }

    private static Optional<GgufMetadata> metadataOf(Inspector entry) {
        if ( ! entry.field("architecture").valid()) return Optional.empty();

        return Optional.of(new GgufMetadata(entry.field("architecture").asString(),
                                            entry.field("contextLength").asLong(),
                                            entry.field("keyValueElementsPerToken").asLong(),
                                            entry.field("vocabularySize").asLong()));
    }

    // A package with an empty root path, such as a {@code ZKApplicationPackage} from ZooKeeper, is not a directory.
    // Since Java 25, {@code File.isDirectory} is true for the empty path, which means the working directory.
    private static boolean canStoreMetadata(ApplicationPackage applicationPackage) {
        var root = applicationPackage.getFileReference(Path.createRoot());
        return ! root.getPath().isEmpty() && root.isDirectory();
    }

    private static void storeMetadata(ApplicationPackage applicationPackage, Map<String, Optional<GgufMetadata>> metadata) {
        var slime = new Slime();
        var entries = slime.setObject().setArray("files");
        metadata.forEach((id, fileMetadata) -> {
            var entry = entries.addObject();
            entry.setString("file", id);
            fileMetadata.ifPresent(value -> {
                entry.setString("architecture", value.architecture());
                entry.setLong("contextLength", value.contextLength());
                entry.setLong("keyValueElementsPerToken", value.keyValueElementsPerToken());
                entry.setLong("vocabularySize", value.vocabularySize());
            });
        });

        applicationPackage.getFile(STORED_METADATA_PATH).writeFile(new StringReader(SlimeUtils.toJson(slime)));
    }

}
