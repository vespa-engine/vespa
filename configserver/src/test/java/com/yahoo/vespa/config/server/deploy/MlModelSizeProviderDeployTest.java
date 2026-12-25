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

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.file.Files;
import java.util.OptionalLong;

import static com.yahoo.yolean.Exceptions.uncheck;
import static org.junit.Assert.assertEquals;

/**
 * Tests that the model which the config server builds on activation gets the sizes that an {@link MlModelSizeProvider}
 * stored in the application package when the config server prepared the application.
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
    public void activated_model_gets_the_size_of_a_package_file_stored_when_the_application_was_prepared() throws IOException {
        var appDir = temporaryFolder.newFolder("app").toPath();
        Files.writeString(appDir.resolve("services.xml"), SERVICES);
        Files.createDirectories(appDir.resolve("models"));
        Files.writeString(appDir.resolve("models/model.gguf"), "x".repeat(1000));
        var sizeProviders = new ComponentRegistry<MlModelSizeProvider>();
        sizeProviders.register(ComponentId.fromString("size-provider"), new StoringMlModelSizeProvider());
        var modelFactory = new VespaModelFactory(new ComponentRegistry<>(), new ComponentRegistry<>(), new ComponentRegistry<>(),
                                                 new ComponentRegistry<>(), sizeProviders, Zone.defaultZone());
        var flagSource = new InMemoryFlagSource().withBooleanFlag(Flags.USE_ML_MODEL_REGISTRY.id(), true);
        var tester = new DeployTester.Builder(temporaryFolder).modelFactory(modelFactory).flagSource(flagSource).build();

        tester.deployApp(appDir.toString());

        var session = tester.applicationRepository().getActiveSession(tester.applicationId()).orElseThrow();
        var model = (VespaModel) session.applicationVersions().orElseThrow().applications().get(0).getModel();
        assertEquals(1000, model.getContainerClusters().get("container").estimatedInferenceMemoryInBytes());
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

}
