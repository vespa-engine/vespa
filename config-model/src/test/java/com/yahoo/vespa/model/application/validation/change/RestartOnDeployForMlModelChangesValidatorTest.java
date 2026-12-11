// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation.change;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.model.api.ApplicationClusterEndpoint;
import com.yahoo.config.model.api.ConfigChangeAction;
import com.yahoo.config.model.api.ConfigChangeRestartAction.ConfigChange;
import com.yahoo.config.model.api.ContainerEndpoint;
import com.yahoo.config.model.api.OnnxModelCost;
import com.yahoo.config.model.api.OnnxModelOptions;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.config.model.deploy.TestProperties;
import com.yahoo.config.model.provision.InMemoryProvisioner;
import com.yahoo.config.model.test.MockApplicationPackage;
import com.yahoo.config.provision.NodeResources;
import com.yahoo.text.Text;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.application.validation.ValidationTester;
import com.yahoo.vespa.model.container.ml.MockMlModelSizeProvider;
import com.yahoo.vespa.model.test.utils.VespaModelCreatorWithMockPkg;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hmusum
 * @author glebashnik
 */
public class RestartOnDeployForMlModelChangesValidatorTest {

    // Must be so large that changing model set or options requires restart (due to using more memory than available),
    // but not so large that deployment will not work at all with one model
    private static final long defaultCost = 635241309;
    private static final long defaultHash = 0;
    // A node with 2 GiB has enough memory for one model of these sizes, but not for the current and the next model at once,
    // so a changed model requires restart
    private static final long onnxModelSize = 200L * 1024 * 1024;
    private static final long ggufModelSize = 400L * 1024 * 1024;


    @Test
    void validate_no_changes() {
        VespaModel current = createModel();
        VespaModel next = createModel();
        List<ConfigChangeAction> result = validateModel(current, next);
        assertEquals(0, result.size());
    }

    @Test
    void validate_changed_estimated_cost() {
        VespaModel current = createModel(onnxModelCost(defaultCost, defaultHash));
        VespaModel next = createModel(onnxModelCost(19 * defaultCost / 20, defaultHash));
        List<ConfigChangeAction> result = validateModel(current, next);
        assertEquals(1, result.size());
        assertTrue(result.get(0).validationId().isEmpty());
        assertEquals("Model 'https://data.vespa-cloud.com/onnx_models/e5-base-v2/model.onnx' has changed (estimated inference memory), need to restart services in container cluster 'cluster1'", result.get(0).getMessage());
        assertEquals(ConfigChangeAction.Type.RESTART, result.get(0).getType());

        var restartAction = (VespaRestartAction) result.get(0);
        assertEquals(ConfigChange.DEFER_UNTIL_RESTART, restartAction.configChange());
    }

    @Test
    void validate_changed_estimated_cost_non_hosted() {
        boolean hosted = false;
        VespaModel current = createModel(onnxModelCost(defaultCost, defaultHash), hosted);
        VespaModel next = createModel(onnxModelCost(19 * defaultCost / 20, defaultHash), hosted);
        List<ConfigChangeAction> result = validateModel(current, next, hosted);
        assertEquals(0, result.size());
    }

    @Test
    void validate_changed_hash() {
        VespaModel current = createModel();
        VespaModel next = createModel(onnxModelCost(defaultCost, 123));
        List<ConfigChangeAction> result = validateModel(current, next);
        assertEquals(1, result.size());
        assertStartsWith("Model 'https://data.vespa-cloud.com/onnx_models/e5-base-v2/model.onnx' has changed (model file)", result);
        assertEquals(ConfigChangeAction.Type.RESTART, result.get(0).getType());

        var restartAction = (VespaRestartAction) result.get(0);
        assertEquals(ConfigChange.DEFER_UNTIL_RESTART, restartAction.configChange());
    }

    @Test
    void validate_changed_option() {
        VespaModel current = createModel();
        VespaModel next = createModel(onnxModelCost(), true, "sequential");
        List<ConfigChangeAction> result = validateModel(current, next);
        assertEquals(1, result.size());
        assertStartsWith("Model 'https://data.vespa-cloud.com/onnx_models/e5-base-v2/model.onnx' has changed (model option(s))", result);
        assertEquals(ConfigChangeAction.Type.RESTART, result.get(0).getType());

        var restartAction = (VespaRestartAction) result.get(0);
        assertEquals(ConfigChange.DEFER_UNTIL_RESTART, restartAction.configChange());
    }

    @Test
    void validate_changed_model_set() {
        VespaModel current = createModel();
        VespaModel next = createModel(onnxModelCost(), true, "parallel", "e5-small-v2");
        List<ConfigChangeAction> result = validateModel(current, next);
        assertEquals(1, result.size());
        assertStartsWith("Model set has changed from [https://data.vespa-cloud.com/onnx_models/e5-base-v2/model.onnx] " +
                                 "to [https://data.vespa-cloud.com/onnx_models/e5-small-v2/model.onnx",
                         result);
        assertEquals(ConfigChangeAction.Type.RESTART, result.get(0).getType());

        var restartAction = (VespaRestartAction) result.get(0);
        assertEquals(ConfigChange.DEFER_UNTIL_RESTART, restartAction.configChange());
    }

    @Test
    void validate_no_changes_with_ml_model_registry() {
        VespaModel current = createModelWithMlModelRegistry(onnxServices("e5-base-v2"), onnxModelSize);
        VespaModel next = createModelWithMlModelRegistry(onnxServices("e5-base-v2"), onnxModelSize);

        List<ConfigChangeAction> result = validateModel(current, next);

        assertEquals(0, result.size());
    }

    @Test
    void validate_changed_size_with_ml_model_registry() {
        VespaModel current = createModelWithMlModelRegistry(onnxServices("e5-base-v2"), onnxModelSize);
        VespaModel next = createModelWithMlModelRegistry(onnxServices("e5-base-v2"), onnxModelSize + 1024 * 1024);

        List<ConfigChangeAction> result = validateModel(current, next);

        assertEquals(1, result.size());
        assertStartsWith("Model 'https://data.vespa-cloud.com/onnx_models/e5-base-v2/model.onnx' has changed (estimated inference memory)", result);
    }

    @Test
    void validate_changed_model_set_with_ml_model_registry() {
        VespaModel current = createModelWithMlModelRegistry(onnxServices("e5-base-v2"), onnxModelSize);
        VespaModel next = createModelWithMlModelRegistry(onnxServices("e5-small-v2"), onnxModelSize);

        List<ConfigChangeAction> result = validateModel(current, next);

        assertEquals(1, result.size());
        assertStartsWith("Model set has changed from [https://data.vespa-cloud.com/onnx_models/e5-base-v2/model.onnx] " +
                         "to [https://data.vespa-cloud.com/onnx_models/e5-small-v2/model.onnx]", result);
    }

    @Test
    void validate_changed_gguf_model_with_ml_model_registry() {
        VespaModel current = createModelWithMlModelRegistry(ggufServices("https://my/url/a.gguf"), ggufModelSize);
        VespaModel next = createModelWithMlModelRegistry(ggufServices("https://my/url/b.gguf"), ggufModelSize);

        List<ConfigChangeAction> result = validateModel(current, next);

        assertEquals(1, result.size());
        assertStartsWith("Model set has changed from [https://my/url/a.gguf] to [https://my/url/b.gguf]", result);
    }

    @Test
    void validate_changed_gguf_options_with_ml_model_registry() {
        VespaModel current = createModelWithMlModelRegistry(ggufServices("https://my/url/a.gguf", "<context-size>512</context-size>"), ggufModelSize);
        VespaModel next = createModelWithMlModelRegistry(ggufServices("https://my/url/a.gguf", "<context-size>1024</context-size>"), ggufModelSize);

        List<ConfigChangeAction> result = validateModel(current, next);

        assertEquals(1, result.size());
        assertStartsWith("Model 'https://my/url/a.gguf' has changed (model option(s))", result);
    }

    @Test
    void validate_leaves_out_the_user_info_and_query_of_a_model_url_in_messages_with_ml_model_registry() {
        var url = "https://user:password@my/url/a.gguf?token=secret";
        VespaModel current = createModelWithMlModelRegistry(ggufServices(url, "<context-size>512</context-size>"), ggufModelSize);
        VespaModel next = createModelWithMlModelRegistry(ggufServices(url, "<context-size>1024</context-size>"), ggufModelSize);

        List<ConfigChangeAction> result = validateModel(current, next);

        assertEquals(1, result.size());
        assertStartsWith("Model 'https://my/url/a.gguf' has changed (model option(s))", result);
    }

    @Test
    void validate_ignores_local_llm_models_with_ml_model_registry() {
        VespaModel current = createModelWithMlModelRegistry(localLlmServices("https://my/url/a.gguf"), ggufModelSize);
        VespaModel next = createModelWithMlModelRegistry(localLlmServices("https://my/url/b.gguf"), ggufModelSize);

        List<ConfigChangeAction> result = validateModel(current, next);

        assertEquals(0, result.size());
    }

    private static List<ConfigChangeAction> validateModel(VespaModel current, VespaModel next) {
        return validateModel(current, next, true);
    }

    private static List<ConfigChangeAction> validateModel(VespaModel current, VespaModel next, boolean hosted) {
        return ValidationTester.validateChanges(new RestartOnDeployForMlModelChangesValidator(),
                                                next,
                                                deployStateBuilder(hosted).previousModel(current).build());
    }

    private static OnnxModelCost onnxModelCost() {
        return onnxModelCost(defaultCost, defaultHash);
    }

    private static OnnxModelCost onnxModelCost(long estimatedCost, long hash) {
        return (appPkg, applicationId, clusterId) -> new OnnxModelCost.Calculator() {

            private final Map<String, OnnxModelCost.ModelInfo> models = new HashMap<>();
            private boolean restartOnDeploy = false;

            @Override
            public long aggregatedModelCostInBytes() { return estimatedCost; }

            @Override
            public void registerModel(ApplicationFile path, OnnxModelOptions onnxModelOptions) {}

            @Override
            public void registerModel(URI uri, OnnxModelOptions onnxModelOptions) {
                models.put(uri.toString(), new OnnxModelCost.ModelInfo(uri.toString(), estimatedCost, hash, onnxModelOptions));
            }

            @Override
            public Map<String, OnnxModelCost.ModelInfo> models() { return models; }

            @Override
            public void setRestartOnDeploy() { restartOnDeploy = true; }

            @Override
            public boolean restartOnDeploy() { return restartOnDeploy; }

            @Override
            public void store() {}
        };
    }

    private static VespaModel createModel() {
        return createModel(onnxModelCost(), true);
    }

    private static VespaModel createModelWithMlModelRegistry(String servicesXml, long modelSizeInBytes) {
        var builder = deployStateBuilder(true)
                .properties(new TestProperties().setHostedVespa(true).setUseMlModelRegistry(true))
                .mlModelSizeProvider(new MockMlModelSizeProvider(uri -> OptionalLong.of(modelSizeInBytes)));
        return hostedModel(builder, servicesXml);
    }

    private static String onnxServices(String modelId) {
        return Text.format("""
                <component id="hf-embedder" type="hugging-face-embedder">
                  <transformer-model model-id="%s"/>
                  <tokenizer-model model-id="e5-base-v2-vocab"/>
                </component>
                """, modelId);
    }

    private static String localLlmServices(String url) {
        return Text.format("""
                <component id="llm" class="ai.vespa.llm.clients.LocalLLM">
                  <config name="ai.vespa.llm.clients.llm-local-client">
                    <model url="%s"/>
                  </config>
                </component>
                """, url);
    }

    private static String ggufServices(String url) {
        return ggufServices(url, "");
    }

    private static String ggufServices(String url, String options) {
        return Text.format("""
                <component id="gguf-embedder" type="gguf-embedder">
                  <transformer-model url="%s"/>
                  %s
                </component>
                """, url, options);
    }

    private static VespaModel createModel(OnnxModelCost onnxModelCost) {
        return createModel(onnxModelCost, true, "parallel");
    }

    private static VespaModel createModel(OnnxModelCost onnxModelCost, boolean hosted) {
        return createModel(onnxModelCost, hosted, "parallel");
    }

    private static VespaModel createModel(OnnxModelCost onnxModelCost, boolean hosted, String executionMode) {
        return createModel(onnxModelCost, hosted, executionMode, "e5-base-v2");
    }

    private static VespaModel createModel(OnnxModelCost onnxModelCost, boolean hosted, String executionMode, String modelId) {
        DeployState.Builder builder = deployStateBuilder(hosted)
                .onnxModelCost(onnxModelCost);
        return hosted ? hostedModel(builder, executionMode, modelId) : nonHostedModel(builder, executionMode, modelId);
    }

    private static VespaModel hostedModel(DeployState.Builder builder, String executionMode, String modelId) {
        var components = Text.format("""
                              <component id="hf-embedder" type="hugging-face-embedder">
                                           <transformer-model model-id="%s" url="https://my/url/%s.onnx"/>
                                           <tokenizer-model model-id="e5-base-v2-vocab" path="app/tokenizer.json"/>
                                           <onnx-execution-mode>%s</onnx-execution-mode>
                              </component>
                          """, modelId, modelId, executionMode);
        return hostedModel(builder, components);
    }

    private static VespaModel hostedModel(DeployState.Builder builder, String components) {
        var servicesXml  = Text.format("""
                          <services version='1.0'>
                            <container id='cluster1' version='1.0'>
                              %s
                              <nodes count='1'>
                                <resources vcpu='1' memory='2Gb' disk='25Gb'/>
                              </nodes>
                            </container>
                          </services>
                          """, components);

        var deploymentXml = """
                            <deployment version='1.0' empty-host-ttl='1d'>
                              <instance id='default'>
                                <prod>
                                  <region>us-east-1</region>
                                  <region empty-host-ttl='0m'>us-north-1</region>
                                  <region>us-west-1</region>
                                </prod>
                              </instance>
                            </deployment>
                            """;

        var applicationPackage = new MockApplicationPackage.Builder()
                .withServices(servicesXml)
                .withDeploymentSpec(deploymentXml)
                .build();

        return new VespaModelCreatorWithMockPkg(applicationPackage).create(builder);
    }

    private static VespaModel nonHostedModel(DeployState.Builder builder, String executionMode, String modelId) {
        var xml = Text.format("""
                                       <services version='1.0'>
                                         <container id='cluster1' version='1.0'>
                                           <http>
                                             <server id='server1' port='8080'/>
                                           </http>
                                         <component id="hf-embedder" type="hugging-face-embedder">
                                           <transformer-model model-id="%s" url="https://my/url/%s.onnx"/>
                                           <tokenizer-model model-id="e5-base-v2-vocab" path="app/tokenizer.json"/>
                                           <onnx-execution-mode>%s</onnx-execution-mode>
                                         </component>
                                         </container>
                                       </services>
                """, modelId, modelId, executionMode);

        return new VespaModelCreatorWithMockPkg(null, xml).create(builder);
    }


    private static DeployState.Builder deployStateBuilder(boolean hosted) {
        var builder = new DeployState.Builder()
                .properties(new TestProperties().setHostedVespa(hosted));
        if (hosted)
            builder.endpoints(Set.of(new ContainerEndpoint("cluster1", ApplicationClusterEndpoint.Scope.zone, List.of("tc.example.com"))))
                    .modelHostProvisioner(new InMemoryProvisioner(5, new NodeResources(1, 2, 25, 0.3), true));
        return builder;
    }

    private static void assertStartsWith(String expected, List<ConfigChangeAction> result) {
        assertTrue(result.get(0).getMessage().startsWith(expected));
    }

}
