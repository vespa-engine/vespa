// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.config.model.api.MlModelSizeProvider;
import com.yahoo.config.model.application.provider.FilesApplicationPackage;
import com.yahoo.config.model.test.MockApplicationPackage;
import com.yahoo.path.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author glebashnik
 */
class GgufMetadataLookupTest {

    private static final URI URL = URI.create("https://example.invalid/model.gguf");
    private static final Path MODEL_PATH = Path.fromString("models/model.gguf");
    private static final GgufMetadata METADATA = new GgufMetadata("qwen3", 32768, 57344, 151669);

    private final List<String> reads = new ArrayList<>();

    @Test
    void reads_the_metadata_of_a_url_from_the_first_64_kib_of_the_file(@TempDir File appDir) {
        var metadata = GgufMetadataLookup.lookUp(applicationPackage(appDir), provider(GgufWriter.bytesOf(METADATA)), urlFile());

        assertEquals(Optional.of(METADATA), metadata);
        assertEquals(List.of("offset 0, length 65536"), reads);
        assertTrue(new File(appDir, GgufMetadataLookup.STORED_METADATA_PATH.getRelative()).exists());
    }

    @Test
    void gives_the_stored_metadata_of_a_url_without_reading_the_file_again(@TempDir File appDir) {
        GgufMetadataLookup.lookUp(applicationPackage(appDir), provider(GgufWriter.bytesOf(METADATA)), urlFile());
        reads.clear();

        var metadata = GgufMetadataLookup.lookUp(applicationPackage(appDir), provider(new byte[0]), urlFile());

        assertEquals(Optional.of(METADATA), metadata);
        assertEquals(List.of(), reads);
    }

    @Test
    void reads_a_file_in_the_application_package_directly_and_not_through_the_provider(@TempDir File appDir) throws IOException {
        writeModel(appDir, GgufWriter.bytesOf(METADATA));
        var applicationPackage = applicationPackage(appDir);

        var metadata = GgufMetadataLookup.lookUp(applicationPackage, provider(new byte[0]), packageFile(applicationPackage));

        assertEquals(Optional.of(METADATA), metadata);
        assertEquals(List.of(), reads);
    }

    @Test
    void gives_the_stored_metadata_of_a_file_which_is_missing_from_the_application_package(@TempDir File appDir) throws IOException {
        writeModel(appDir, GgufWriter.bytesOf(METADATA));
        GgufMetadataLookup.lookUp(applicationPackage(appDir), provider(new byte[0]), packageFile(applicationPackage(appDir)));
        // A package in ZooKeeper holds the stored metadata, but not the model files.
        // Without the model file, the lookup can only return the stored metadata.
        Files.delete(appDir.toPath().resolve(MODEL_PATH.getRelative()));
        var applicationPackage = applicationPackage(appDir);

        var metadata = GgufMetadataLookup.lookUp(applicationPackage, provider(new byte[0]), packageFile(applicationPackage));

        assertEquals(Optional.of(METADATA), metadata);
    }

    @Test
    void stores_unknown_metadata_so_that_later_lookups_do_not_read_the_file_again(@TempDir File appDir) {
        var unknown = GgufMetadataLookup.lookUp(applicationPackage(appDir), provider("not a GGUF file".getBytes(StandardCharsets.UTF_8)), urlFile());
        reads.clear();

        var metadata = GgufMetadataLookup.lookUp(applicationPackage(appDir), provider(GgufWriter.bytesOf(METADATA)), urlFile());

        assertEquals(Optional.empty(), unknown);
        assertEquals(Optional.empty(), metadata);
        assertEquals(List.of(), reads);
    }

    @Test
    void reads_no_file_for_an_application_package_which_is_not_a_directory(@TempDir File tempDir) {
        var applicationPackage = new MockApplicationPackage.Builder().withRoot(new File(tempDir, "missing")).build();

        var metadata = GgufMetadataLookup.lookUp(applicationPackage, provider(GgufWriter.bytesOf(METADATA)), urlFile());

        assertEquals(Optional.empty(), metadata);
        assertEquals(List.of(), reads);
    }

    @Test
    void metadata_after_the_first_64_kib_of_a_file_is_unknown(@TempDir File appDir) throws IOException {
        var tokens = new String[10_000];
        for (int i = 0; i < tokens.length; i++) tokens[i] = "token" + i;
        var file = new GgufWriter()
                .tokens(tokens)
                .string("general.architecture", "llama")
                .uint32("llama.context_length", 4096)
                .uint32("llama.block_count", 2)
                .end();
        var bytes = file.bytes();

        var metadata = GgufMetadataLookup.lookUp(applicationPackage(appDir), provider(bytes), urlFile());

        assertTrue(bytes.length > GgufMetadataLookup.READ_LENGTH);
        assertEquals(Optional.of(new GgufMetadata("llama", 4096, 0, 10_000)), file.read());
        assertEquals(Optional.empty(), metadata);
    }

    private MlModelSizeProvider provider(byte[] urlContents) {
        var contents = new MockMlModelSizeProvider(uri -> OptionalLong.empty(), uri -> Optional.of(urlContents));
        return new MlModelSizeProvider() {

            @Override
            public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, ApplicationFile file) { return OptionalLong.empty(); }

            @Override
            public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, URI uri) { return OptionalLong.empty(); }

            @Override
            public Optional<byte[]> readBytes(ApplicationPackage applicationPackage, URI uri, long offset, int length) {
                reads.add("offset " + offset + ", length " + length);
                return contents.readBytes(applicationPackage, uri, offset, length);
            }

        };
    }

    private static MlModelFile urlFile() {
        return new MlModelFile(Optional.of(URL), Optional.empty());
    }

    private static MlModelFile packageFile(ApplicationPackage applicationPackage) {
        return MlModelFile.of(applicationPackage.getFile(MODEL_PATH));
    }

    private static void writeModel(File appDir, byte[] bytes) throws IOException {
        var model = appDir.toPath().resolve(MODEL_PATH.getRelative());
        Files.createDirectories(model.getParent());
        Files.write(model, bytes);
    }

    private static ApplicationPackage applicationPackage(File appDir) {
        return FilesApplicationPackage.fromDir(appDir, Map.of());
    }

}
