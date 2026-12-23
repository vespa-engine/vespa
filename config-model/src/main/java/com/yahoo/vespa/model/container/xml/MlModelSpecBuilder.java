// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.xml;

import ai.vespa.llm.clients.LlmLocalClientConfig;
import ai.vespa.llm.clients.LocalLLM;
import ai.vespa.llm.clients.OnnxEncoderDecoder;
import ai.vespa.llm.generation.OnnxEncoderDecoderConfig;
import com.yahoo.config.model.api.OnnxModelOptions;
import com.yahoo.config.model.builder.xml.XmlHelper;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.path.Path;
import com.yahoo.text.XML;
import com.yahoo.vespa.config.ConfigPayload;
import com.yahoo.vespa.model.builder.xml.dom.DomConfigPayloadBuilder;
import com.yahoo.vespa.model.container.ml.GgufMetadataLookup;
import com.yahoo.vespa.model.container.ml.LocalLLMSpec;
import com.yahoo.vespa.model.container.ml.MlModelFile;
import com.yahoo.vespa.model.container.ml.MlModelSpec;
import com.yahoo.vespa.model.container.ml.OnnxModelSpec;
import com.yahoo.yolean.Exceptions;
import org.w3c.dom.Element;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Builds the specs of the machine learning models of a component which services.xml declares by its class,
 * from the config of the component.
 * {@code LocalLLM} and {@code OnnxEncoderDecoder} have no component type of their own, so their models are known only from their config.
 *
 * @author glebashnik
 */
public final class MlModelSpecBuilder {

    private static final String LOCAL_LLM_CONFIG = LlmLocalClientConfig.CONFIG_DEF_NAMESPACE + "." + LlmLocalClientConfig.CONFIG_DEF_NAME;
    private static final String ONNX_ENCODER_DECODER_CONFIG = OnnxEncoderDecoderConfig.CONFIG_DEF_NAMESPACE + "." + OnnxEncoderDecoderConfig.CONFIG_DEF_NAME;

    private MlModelSpecBuilder() {}

    /** Returns the specs of the models of the given component element, which declares a component of the given class. */
    public static List<MlModelSpec> build(DeployState state, String className, Element component) {
        if (className.equals(LocalLLM.class.getName())) {
            var config = config(component, LOCAL_LLM_CONFIG);
            var file = config.flatMap(c -> modelFile(state, c, "model"));
            if (file.isEmpty()) return List.of();

            return List.of(new LocalLLMSpec(file.get(), localLlmConfig(state, component, config.get()), GgufMetadataLookup.lookUp(state, file.get())));
        }

        if (className.equals(OnnxEncoderDecoder.class.getName())) {
            var config = config(component, ONNX_ENCODER_DECODER_CONFIG);
            if (config.isEmpty()) return List.of();

            var specs = new ArrayList<MlModelSpec>();
            onnxModelSpec(state, config.get(), "encoder").ifPresent(specs::add);
            onnxModelSpec(state, config.get(), "decoder").ifPresent(specs::add);
            return List.copyOf(specs);
        }

        return List.of();
    }

    // Builds the config of the given element as {@code UserConfigBuilder} builds it for the component.
    // So the config has the defaults of llm-local-client.def for the fields which services.xml leaves out.
    // {@code UserConfigBuilder} merges several elements of the same config, but this method reads only the given one.
    // An invalid value fails the deployment, since the component cannot get its config at runtime either.
    // The message leaves out the exceptions of the config code, since their messages hold the whole config.
    private static LlmLocalClientConfig localLlmConfig(DeployState state, Element component, Element config) {
        var definition = state.getConfigDefinition(DomConfigPayloadBuilder.parseConfigName(config));
        var payload = new DomConfigPayloadBuilder(definition.orElse(null)).build(config);
        try {
            return ConfigPayload.fromBuilder(payload).toInstance(LlmLocalClientConfig.class, "");
        } catch (RuntimeException e) {
            var cause = Exceptions.findRootCause(e, Throwable.class).orElse(e);
            throw new IllegalArgumentException("Invalid config '" + LOCAL_LLM_CONFIG + "' of component '" + component.getAttribute("id") + "': " +
                                               cause.getMessage());
        }
    }

    private static Optional<MlModelSpec> onnxModelSpec(DeployState state, Element config, String prefix) {
        var options = onnxModelOptions(config, prefix);
        return modelFile(state, config, prefix + "Model").map(file -> new OnnxModelSpec(file, options));
    }

    private static OnnxModelOptions onnxModelOptions(Element config, String prefix) {
        var options = OnnxModelOptions.empty();
        var executionMode = childValue(config, prefix + "OnnxExecutionMode");
        if (executionMode.isPresent()) options = options.withExecutionMode(executionMode.get());
        var interOpThreads = childValue(config, prefix + "OnnxInterOpThreads").map(Integer::parseInt);
        if (interOpThreads.isPresent()) options = options.withInterOpThreads(interOpThreads.get());
        var intraOpThreads = childValue(config, prefix + "OnnxIntraOpThreads").map(Integer::parseInt);
        if (intraOpThreads.isPresent()) options = options.withIntraOpThreads(intraOpThreads.get());
        return options;
    }

    private static Optional<Element> config(Element component, String name) {
        return XML.getChildren(component, "config").stream().filter(config -> config.getAttribute("name").equals(name)).findFirst();
    }

    private static Optional<String> childValue(Element config, String name) {
        return child(config, name).map(element -> element.getTextContent().trim());
    }

    // {@code DomConfigPayloadBuilder} accepts the dashed name of a config field as well, such as encoder-model for encoderModel.
    private static Optional<Element> child(Element config, String fieldName) {
        return XML.getChildren(config).stream()
                  .filter(element -> DomConfigPayloadBuilder.extractName(element).equals(fieldName))
                  .findFirst();
    }

    private static Optional<MlModelFile> modelFile(DeployState state, Element config, String name) {
        var model = child(config, name);
        if (model.isEmpty()) return Optional.empty();

        var url = XmlHelper.getOptionalAttribute(model.get(), "url").flatMap(MlModelSpecBuilder::parseUrl);
        var file = XmlHelper.getOptionalAttribute(model.get(), "path").map(path -> state.getApplicationPackage().getFile(Path.fromString(path)));
        if (url.isEmpty() && file.isEmpty()) return Optional.empty();
        return Optional.of(new MlModelFile(url, file));
    }

    // {@code UrlReference} accepts any string as the URL of a model in a config, so the URL may not be a valid URI.
    private static Optional<URI> parseUrl(String url) {
        try {
            return Optional.of(new URI(url));
        } catch (URISyntaxException e) {
            return Optional.empty();
        }
    }

}
