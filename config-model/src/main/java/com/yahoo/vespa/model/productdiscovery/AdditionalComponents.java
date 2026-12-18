// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.productdiscovery;

import com.yahoo.component.ComponentId;
import com.yahoo.config.model.builder.xml.XmlHelper;
import org.w3c.dom.Element;

import java.io.StringReader;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Components to add to container clusters on top of what the application package declares: the programmatic
 * equivalent of {@code <component>} entries in the {@code <container>} elements of services.xml, for components the
 * container model builder must see while it builds a cluster, because it decides from them, for example whether
 * GGUF embedders run in Triton. A component that needs the built cluster, such as one that binds to its ports or
 * joins its chains, belongs in a config model instead. The contract:
 * <ul>
 *   <li>They name no container cluster: every application container cluster gets every component listed here, as
 *       if each {@code <container>} element contained them. So a provider must either require the application to
 *       have a single container cluster, or accept that each cluster gets them.</li>
 *   <li>Each is a {@code <component>} element, as XML, with an {@code id} whose name is unique within the list.
 *       This record checks that, since they skip the services.xml schema validation that hand-written components
 *       get. An additional component is otherwise built as if the application had written it, so {@code type},
 *       {@code class}, {@code bundle}, model references and {@code <config>} work as there, and a {@code class} must
 *       be in a bundle the container has.</li>
 *   <li>They are built after the application's own components, in list order. An application component with the
 *       same id fails the deployment, because the config model that asked for the component relies on its own.</li>
 *   <li>Like additional schemas and declarations, they must be computed from the application package alone, without
 *       clocks, network or local state, since every config server builds the model on its own and must get the same.</li>
 * </ul>
 *
 * @param components the {@code <component>} elements to add, as XML that a {@code <container>} element of services.xml would accept
 *
 * @author sebasabe
 */
public record AdditionalComponents(List<String> components) {

    public AdditionalComponents {
        components = List.copyOf(components);
        Set<String> names = new HashSet<>();
        for (String xml : components) {
            String name = ComponentId.fromString(componentElement(xml).getAttribute("id")).getName();
            if ( ! names.add(name))
                throw new IllegalArgumentException("More than one additional component has an id with the name '" + name + "'");
        }
    }

    public static AdditionalComponents none() { return new AdditionalComponents(List.of()); }

    /** Returns the given additional component as a {@code <component>} element with an id, parsed like services.xml. */
    public static Element componentElement(String xml) {
        Element component;
        try {
            component = XmlHelper.getDocument(new StringReader(xml)).getDocumentElement();
        }
        catch (RuntimeException e) {
            throw new IllegalArgumentException("An additional component is not well-formed XML: " + xml, e);
        }
        if ( ! component.getTagName().equals("component") || component.getAttribute("id").isBlank())
            throw new IllegalArgumentException("An additional component must be a <component> element with an id, but is: " + xml);
        return component;
    }

}
