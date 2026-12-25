// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;

/**
 * The tensorFromWeightedSet rank feature.
 *
 * @author bratseth
 */
public class TensorFromWeightedSetFeature extends TypedRankFeature {

    @Override
    public String name() { return "tensorFromWeightedSet"; }

    @Override
    protected Optional<TensorType> resolveType(Reference reference, Map<Reference, TensorType> featureTypes) {
        return Optional.of(new TensorType.Builder(TensorType.Value.DOUBLE).mapped(resolveDimension(reference)).build());
    }

}
