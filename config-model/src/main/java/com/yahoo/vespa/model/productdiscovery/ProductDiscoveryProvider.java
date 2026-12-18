// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.productdiscovery;

import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.vespa.model.addons.AdditionalComponents;
import com.yahoo.vespa.model.addons.AdditionalContent;

/**
 * Provides the platform-owned Vespa Product Discovery content. Consulted for every application
 * built in hosted Vespa when the {@code product-discovery} feature flag is enabled for the
 * application — whether the application uses the {@code <product-discovery>} services.xml
 * element is not checked by the caller. Provider implementations must detect it from the
 * application package.
 *
 * At most one provider may be registered per config model version, and it must provide that
 * version's content.
 *
 * @author sebasabe
 */
public interface ProductDiscoveryProvider {

    /**
     * Returns the schemas and document declarations of {@link #additions}, as the config-model-api record.
     * {@link #additions} converts it by default, for providers that implement only this method.
     */
    // TODO: Remove when the cloud provider implements additions(), and deprecate com.yahoo.config.model.api.AdditionalContent then.
    com.yahoo.config.model.api.AdditionalContent additionalContent(ApplicationPackage applicationPackage);

    /**
     * Returns what to add to this application before its config models are built, from one reading
     * of the package: schemas, the content cluster document declarations of those schemas, and the
     * components to add to container clusters, under the contract of {@link AdditionalComponents}. Implementations decide
     * from the package what to provide: {@link ProductDiscoveryAdditions#none()} for an application that does not
     * use the {@code <product-discovery>} element, and otherwise the content keyed on the element's
     * version, so element versions can carry different schema families. Schemas and declarations
     * come in one result because they must match, which {@link AdditionalContent} checks.
     *
     * The declarations apply to every content cluster of the application, and the components to every
     * container cluster, so a provider must either require the application to have a single cluster of
     * each, or accept that each cluster stores every declared type and gets every component. Version 1.0
     * of {@code <product-discovery>} requires a single content cluster and a single container cluster; an
     * element version supporting several must give {@link AdditionalContent.DocumentTypeDeclaration} and
     * {@link AdditionalComponents} a cluster reference.
     *
     * The default converts {@link #additionalContent} and adds no components.
     */
    default ProductDiscoveryAdditions additions(ApplicationPackage applicationPackage) {
        return new ProductDiscoveryAdditions(AdditionalContent.from(additionalContent(applicationPackage)), AdditionalComponents.none());
    }

}
