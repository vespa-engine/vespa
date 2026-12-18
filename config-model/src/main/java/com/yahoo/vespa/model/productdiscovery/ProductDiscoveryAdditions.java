// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.productdiscovery;

import com.yahoo.vespa.model.addons.AdditionalComponents;
import com.yahoo.vespa.model.addons.AdditionalContent;

import java.util.Objects;

/**
 * What a {@link ProductDiscoveryProvider} adds to an application before its config models are built. Each part
 * checks its own invariants.
 *
 * @param content the schemas and their document declarations
 * @param components the components to add to container clusters
 *
 * @author sebasabe
 */
public record ProductDiscoveryAdditions(AdditionalContent content, AdditionalComponents components) {

    public ProductDiscoveryAdditions {
        Objects.requireNonNull(content, "content cannot be null");
        Objects.requireNonNull(components, "components cannot be null");
    }

    public static ProductDiscoveryAdditions none() {
        return new ProductDiscoveryAdditions(AdditionalContent.none(), AdditionalComponents.none());
    }

}
