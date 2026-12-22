// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.config.model.ApplicationPackageTester;
import com.yahoo.config.model.NullConfigModelRegistry;
import com.yahoo.config.model.api.ApplicationClusterEndpoint;
import com.yahoo.config.model.api.ContainerEndpoint;
import com.yahoo.config.model.api.OnnxModelCost;
import com.yahoo.config.model.api.OnnxModelOptions;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.config.model.deploy.TestProperties;
import com.yahoo.config.model.provision.InMemoryProvisioner;
import com.yahoo.config.model.test.MockApplicationPackage;
import com.yahoo.config.provision.ApplicationId;
import com.yahoo.config.provision.ClusterSpec;
import com.yahoo.config.provision.Environment;
import com.yahoo.config.provision.NodeResources;
import com.yahoo.config.provision.RegionName;
import com.yahoo.config.provision.SystemName;
import com.yahoo.config.provision.Zone;
import com.yahoo.schema.derived.TestableDeployLogger;
import com.yahoo.text.Text;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.container.ml.GgufMetadata;
import com.yahoo.vespa.model.container.ml.GgufWriter;
import com.yahoo.vespa.model.container.ml.MockMlModelSizeProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author bjorncs
 * @author glebashnik
 */
class JvmHeapSizeValidatorTest {

    @Test
    void fails_on_too_low_jvm_percentage() throws IOException, SAXException {
        var deployState = createDeployState(9, 7L * 1024 * 1024 * 1024);
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);
        ValidationTester.expect(new JvmHeapSizeValidator(), model, deployState,
                                "Allocated percentage of memory of JVM in cluster 'container' is too low (12% < 15%). Estimated inference memory is 7.00GB");
    }

    @Test
    void fails_on_too_low_heap_size() throws IOException, SAXException {
        var deployState = createDeployState(2.3, 1024L * 1024 * 1024);
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);
        ValidationTester.expect(new JvmHeapSizeValidator(), model, deployState,
                                "Allocated memory to JVM in cluster 'container' is too low (0.51GB < 0.60GB). Estimated inference memory is 1.00GB.");
    }

    @Test
    void accepts_adequate_heap_size() throws IOException, SAXException {
        var deployState = createDeployState(8, 1024L * 1024 * 1024);
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);
        assertDoesNotThrow(() -> ValidationTester.validate(new JvmHeapSizeValidator(), model, deployState));
    }

    @Test
    void fails_on_too_low_jvm_percentage_with_gguf_model() throws IOException, SAXException {
        var deployState = ggufDeployStateBuilder(9, "")
                .mlModelSizeProvider(new MockMlModelSizeProvider(uri -> OptionalLong.of(7L * 1024 * 1024 * 1024)))
                .build();
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);
        ValidationTester.expect(new JvmHeapSizeValidator(), model, deployState,
                                "Allocated percentage of memory of JVM in cluster 'container' is too low (11% < 15%). Estimated inference memory is 7.13GB");
    }

    @Test
    void warns_of_gguf_model_of_unknown_size() throws IOException, SAXException {
        var logger = new TestableDeployLogger();
        var deployState = ggufDeployStateBuilder(16, "")
                .mlModelSizeProvider(new MockMlModelSizeProvider(uri -> OptionalLong.empty()))
                .deployLogger(logger)
                .build();
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);

        ValidationTester.validate(new JvmHeapSizeValidator(), model, deployState);

        assertEquals(List.of("Vespa could not get the size of the model files 'https://my/url/model.gguf' in cluster 'container'. " +
                             "The estimated inference memory uses a default size for each of them, which may be too small. " +
                             "If the models need more memory, set <inference><memory> in the container cluster."),
                     unknownSizeWarnings(logger));
    }

    @Test
    void does_not_warn_of_gguf_model_of_known_size() throws IOException, SAXException {
        var logger = new TestableDeployLogger();
        var deployState = ggufDeployStateBuilder(16, "")
                .mlModelSizeProvider(new MockMlModelSizeProvider(uri -> OptionalLong.of(1024L * 1024 * 1024)))
                .deployLogger(logger)
                .build();
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);

        ValidationTester.validate(new JvmHeapSizeValidator(), model, deployState);

        assertEquals(List.of(), unknownSizeWarnings(logger));
    }

    @Test
    void warns_of_gguf_model_of_unknown_metadata(@TempDir Path appDir) throws IOException, SAXException {
        var logger = new TestableDeployLogger();
        var deployState = ggufDeployStateBuilder(16, appDir)
                .mlModelSizeProvider(new MockMlModelSizeProvider(uri -> OptionalLong.of(1024L * 1024 * 1024), uri -> Optional.empty()))
                .deployLogger(logger)
                .build();
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);

        ValidationTester.validate(new JvmHeapSizeValidator(), model, deployState);

        assertEquals(List.of("Vespa could not read the metadata of the model files 'https://my/url/model.gguf' in cluster 'container'. " +
                             "The estimated inference memory leaves out the memory which depends on the metadata, such as a KV cache, so it may be too small. " +
                             "If the models need more memory, set <inference><memory> in the container cluster."),
                     unknownMetadataWarnings(logger));
    }

    @Test
    void does_not_warn_of_gguf_model_of_known_metadata(@TempDir Path appDir) throws IOException, SAXException {
        var logger = new TestableDeployLogger();
        var gguf = GgufWriter.bytesOf(new GgufMetadata("qwen3", 1024, 1000, 100));
        var deployState = ggufDeployStateBuilder(16, appDir)
                .mlModelSizeProvider(new MockMlModelSizeProvider(uri -> OptionalLong.of(1024L * 1024 * 1024), uri -> Optional.of(gguf)))
                .deployLogger(logger)
                .build();
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);

        ValidationTester.validate(new JvmHeapSizeValidator(), model, deployState);

        assertEquals(List.of(), unknownMetadataWarnings(logger));
    }

    @Test
    void does_not_warn_of_gguf_model_of_unknown_size_with_configured_inference_memory() throws IOException, SAXException {
        var logger = new TestableDeployLogger();
        var inference = "<inference><memory>2Gb</memory></inference>";
        var deployState = ggufDeployStateBuilder(16, inference)
                .mlModelSizeProvider(new MockMlModelSizeProvider(uri -> OptionalLong.empty()))
                .deployLogger(logger)
                .build();
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);

        ValidationTester.validate(new JvmHeapSizeValidator(), model, deployState);

        assertEquals(List.of(), unknownSizeWarnings(logger));
    }

    @Test
    void fails_on_too_low_jvm_percentage_with_triton_onnx_model_cost_factor() throws IOException, SAXException {
        var deployState = createDeployStateWithTriton(9, 5L * 1024 * 1024 * 1024, 1.5);
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);
        ValidationTester.expect(new JvmHeapSizeValidator(), model, deployState,
                                "Allocated percentage of memory of JVM in cluster 'container' is too low (7% < 15%). Estimated inference memory is 7.50GB");
    }

    @Test
    void accepts_adequate_jvm_percentage_with_triton_onnx_model_cost_factor_of_one() throws IOException, SAXException {
        var deployState = createDeployStateWithTriton(9, 5L * 1024 * 1024 * 1024, 1.0);
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);
        assertDoesNotThrow(() -> ValidationTester.validate(new JvmHeapSizeValidator(), model, deployState));
    }

    @Test
    void accepts_services_with_explicit_jvm_size() throws IOException, SAXException {
        String servicesXml =
                """
                <?xml version="1.0" encoding="utf-8" ?>
                <services version='1.0'>
                    <container version='1.0'>
                        <nodes count="2">
                            <jvm allocated-memory='5%'/>
                            <resources vcpu="4" memory="2Gb" disk="125Gb"/>
                        </nodes>
                        <component id="hf-embedder" type="hugging-face-embedder">
                            <transformer-model url="https://my/url/model.onnx"/>
                            <tokenizer-model path="app/tokenizer.json"/>
                        </component>
                    </container>
                </services>""";
        var deployState = createDeployState(servicesXml, 2, 1024L * 1024 * 1024);
        var model = new VespaModel(new NullConfigModelRegistry(), deployState);
        assertDoesNotThrow(() -> ValidationTester.validate(new JvmHeapSizeValidator(), model, deployState));
    }

    private static DeployState createDeployState(String servicesXml, double nodeGb, long modelCostBytes) {
        return deployStateBuilder(servicesXml, nodeGb, modelCostBytes).build();
    }

    private static DeployState createDeployStateWithTriton(double nodeGb, long modelCostBytes, double tritonOnnxModelCostFactor) {
        return deployStateBuilder(servicesXml(nodeGb), nodeGb, modelCostBytes)
                .properties(new TestProperties().setHostedVespa(true)
                                                .setUseTriton(true)
                                                .setTritonOnnxModelCostFactor(tritonOnnxModelCostFactor))
                .zone(new Zone(SystemName.Public, Environment.prod, RegionName.defaultName()))
                .sidecarProvider((clusterId, minNodeResources, needTriton) -> List.of())
                .build();
    }

    private static DeployState.Builder deployStateBuilder(String servicesXml, double nodeGb, long modelCostBytes) {
        return new DeployState.Builder()
                .applicationPackage(
                        new MockApplicationPackage.Builder()
                                .withServices(servicesXml)
                                .build())
                .modelHostProvisioner(new InMemoryProvisioner(5, new NodeResources(4, nodeGb, 125, 0.3), true))
                .endpoints(Set.of(new ContainerEndpoint("container", ApplicationClusterEndpoint.Scope.zone, List.of("c.example.com"))))
                .properties(new TestProperties().setHostedVespa(true))
                .onnxModelCost(new ModelCostDummy(modelCostBytes));
    }

    private static DeployState.Builder ggufDeployStateBuilder(double nodeGb, String clusterElements) {
        return deployStateBuilder(ggufServicesXml(nodeGb, clusterElements), nodeGb, 0)
                .properties(new TestProperties().setHostedVespa(true).setUseMlModelRegistry(true));
    }

    // The metadata of a model is looked up only for an application package in a directory, which can store it.
    private static DeployState.Builder ggufDeployStateBuilder(double nodeGb, Path appDir) throws IOException {
        Files.writeString(appDir.resolve("services.xml"), ggufServicesXml(nodeGb, ""));
        return ggufDeployStateBuilder(nodeGb, "").applicationPackage(ApplicationPackageTester.create(appDir.toString()).app());
    }

    private static String ggufServicesXml(double nodeGb, String clusterElements) {
        return Text.format("""
                <?xml version="1.0" encoding="utf-8" ?>
                <services version='1.0'>
                    <container version='1.0'>
                        <nodes count="2">
                            <resources vcpu="4" memory="%fGb" disk="125Gb"/>
                        </nodes>
                        %s
                        <component id="gguf-embedder" type="gguf-embedder">
                            <transformer-model url="https://my/url/model.gguf"/>
                        </component>
                    </container>
                </services>""", nodeGb, clusterElements);
    }

    private static List<String> unknownMetadataWarnings(TestableDeployLogger logger) {
        return logger.warnings.stream().filter(warning -> warning.startsWith("Vespa could not read the metadata")).toList();
    }

    private static List<String> unknownSizeWarnings(TestableDeployLogger logger) {
        return logger.warnings.stream().filter(warning -> warning.startsWith("Vespa could not get the size")).toList();
    }

    private static DeployState createDeployState(double nodeGb, long modelCostBytes) {
        return createDeployState(servicesXml(nodeGb), nodeGb, modelCostBytes);
    }

    private static String servicesXml(double nodeGb) {
        return Text.format("""
                <?xml version="1.0" encoding="utf-8" ?>
                <services version='1.0'>
                    <container version='1.0'>
                        <nodes count="2">
                            <resources vcpu="4" memory="%fGb" disk="125Gb"/>
                        </nodes>
                        <component id="hf-embedder" type="hugging-face-embedder">
                            <transformer-model url="https://my/url/model.onnx"/>
                            <tokenizer-model path="app/tokenizer.json"/>
                        </component>
                    </container>
                </services>""", nodeGb);
    }

    private static class ModelCostDummy implements OnnxModelCost, OnnxModelCost.Calculator {
        final AtomicLong totalCost = new AtomicLong();
        final long modelCost;

        ModelCostDummy(long modelCost) { this.modelCost = modelCost; }

        @Override public Calculator newCalculator(ApplicationPackage appPkg, ApplicationId applicationId, ClusterSpec.Id clusterId) { return this; }
        @Override public Map<String, ModelInfo> models() { return Map.of(); }
        @Override public void setRestartOnDeploy() {}
        @Override public boolean restartOnDeploy() { return false;}
        @Override public void store() {}
        @Override public long aggregatedModelCostInBytes() { return totalCost.get(); }
        @Override public void registerModel(ApplicationFile path, OnnxModelOptions onnxModelOptions) {}

        @Override
        public void registerModel(URI uri, OnnxModelOptions onnxModelOptions) {
            assertEquals("https://my/url/model.onnx", uri.toString());
            totalCost.addAndGet(modelCost);
        }

    }

}
