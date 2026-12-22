// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.config.server.deploy;

import com.yahoo.component.ComponentId;
import com.yahoo.component.provider.ComponentRegistry;
import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.config.model.api.MlModelSizeProvider;
import com.yahoo.config.provision.Zone;
import com.yahoo.io.IOUtils;
import com.yahoo.path.Path;
import com.yahoo.vespa.flags.Flags;
import com.yahoo.vespa.flags.InMemoryFlagSource;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.VespaModelFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.OptionalLong;

import static com.yahoo.yolean.Exceptions.uncheck;
import static org.junit.Assert.assertEquals;

/**
 * Tests the model which the config server builds from ZooKeeper when it activates an application.
 * That model gets the sizes which an {@link MlModelSizeProvider} stored in the application package during prepare.
 * That model also gets the GGUF metadata which the config model stored there.
 *
 * @author glebashnik
 */
public class MlModelSizeProviderDeployTest {

    private static final String SERVICES = """
            <services version="1.0">
              <container id="container" version="1.0">
                <component id="embedder" type="gguf-embedder">
                  <transformer-model path="models/model.gguf"/>
                </component>
              </container>
            </services>
            """;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void activated_model_gets_the_size_and_the_gguf_metadata_of_a_package_file_stored_when_the_application_was_prepared() throws IOException {
        var appDir = temporaryFolder.newFolder("app").toPath();
        Files.writeString(appDir.resolve("services.xml"), SERVICES);
        Files.createDirectories(appDir.resolve("models"));
        var model = ggufHeader("llama", 4096, 2, 64, 4);
        Files.write(appDir.resolve("models/model.gguf"), model);
        var sizeProviders = new ComponentRegistry<MlModelSizeProvider>();
        sizeProviders.register(ComponentId.fromString("size-provider"), new StoringMlModelSizeProvider());
        var modelFactory = new VespaModelFactory(new ComponentRegistry<>(), new ComponentRegistry<>(), new ComponentRegistry<>(),
                                                 new ComponentRegistry<>(), sizeProviders, Zone.defaultZone());
        var flagSource = new InMemoryFlagSource().withBooleanFlag(Flags.USE_ML_MODEL_REGISTRY.id(), true);
        var tester = new DeployTester.Builder(temporaryFolder).modelFactory(modelFactory).flagSource(flagSource).build();

        tester.deployApp(appDir.toString());

        var session = tester.applicationRepository().getActiveSession(tester.applicationId()).orElseThrow();
        var activatedModel = (VespaModel) session.applicationVersions().orElseThrow().applications().get(0).getModel();
        // The estimate of the GGUF model is the file size, 128 MiB of compute buffers and a KV cache.
        // The KV cache holds the trained context of 4096 tokens in f16.
        // The model has 2 layers with 4 heads of 64 / 4 = 16 key and 16 value elements.
        assertEquals(model.length + 128L * 1024 * 1024 + 4096 * 2 * 4 * (16 + 16) * 2,
                     activatedModel.getContainerClusters().get("container").estimatedInferenceMemoryInBytes());
    }

    /** Stores the size of each package file in the application package, and reads the stored size before it reads the file. */
    private static class StoringMlModelSizeProvider implements MlModelSizeProvider {

        @Override
        public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, ApplicationFile file) {
            var storedSizePath = ApplicationPackage.MODELS_GENERATED_REPLICATED_DIR.append("size-of-" + file.getPath().getName());
            var storedSize = applicationPackage.getFile(storedSizePath);
            if (storedSize.exists())
                return OptionalLong.of(Long.parseLong(uncheck(() -> IOUtils.readAll(storedSize.createReader()))));
            if ( ! file.exists()) return OptionalLong.empty();

            uncheck(() -> Files.createDirectories(applicationPackage.getFileReference(storedSizePath).toPath().getParent()));
            storedSize.writeFile(new StringReader(String.valueOf(file.getSize())));
            return OptionalLong.of(file.getSize());
        }

        @Override
        public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, URI uri) {
            return OptionalLong.empty();
        }

    }

    /** Returns the start of a GGUF file with the given metadata of a model. */
    private static byte[] ggufHeader(String architecture, int contextLength, int blockCount, int embeddingLength, int headCount) {
        var numbers = new LinkedHashMap<String, Integer>();
        numbers.put(architecture + ".context_length", contextLength);
        numbers.put(architecture + ".block_count", blockCount);
        numbers.put(architecture + ".embedding_length", embeddingLength);
        numbers.put(architecture + ".attention.head_count", headCount);

        var out = new ByteArrayOutputStream();
        out.writeBytes("GGUF".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(littleEndian(4).putInt(3).array()); // Version
        out.writeBytes(littleEndian(8).putLong(0).array()); // The number of tensors
        out.writeBytes(littleEndian(8).putLong(1 + numbers.size()).array()); // The number of key-value pairs
        writeGgufString(out, "general.architecture");
        out.writeBytes(littleEndian(4).putInt(8).array()); // The type of a string
        writeGgufString(out, architecture);
        numbers.forEach((key, value) -> {
            writeGgufString(out, key);
            out.writeBytes(littleEndian(4).putInt(4).array()); // The type of a 32-bit unsigned integer
            out.writeBytes(littleEndian(4).putInt(value).array());
        });
        return out.toByteArray();
    }

    private static void writeGgufString(ByteArrayOutputStream out, String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeBytes(littleEndian(8).putLong(bytes.length).array());
        out.writeBytes(bytes);
    }

    private static ByteBuffer littleEndian(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

}
