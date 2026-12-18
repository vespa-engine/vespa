// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.productdiscovery;

import com.yahoo.vespa.model.addons.AdditionalContent;

import java.util.Objects;

/**
 * What a {@link ProductDiscoveryProvider} adds to an application before its config models are built.
 *
 * @param content the schemas and their document declarations
 * @param requiresTritonForLlamacpp whether container clusters must run llama.cpp in Triton, because the
 *                                  provider adds GGUF embedders to them after they are built
 *
 * @author sebasabe
 */
public record ProductDiscoveryAdditions(AdditionalContent content, boolean requiresTritonForLlamacpp) {

    public ProductDiscoveryAdditions {
        Objects.requireNonNull(content, "content cannot be null");
    }

    public static ProductDiscoveryAdditions none() {
        return new ProductDiscoveryAdditions(AdditionalContent.none(), false);
    }

}
