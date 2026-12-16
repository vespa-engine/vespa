// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The tensorFromWeightedSet rank feature.
 *
 * @author bratseth
 */
public class TensorFromWeightedSetFeature extends TypedRankFeature {

    @Override
    public String name() { return "tensorFromWeightedSet"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        return Optional.of(new TensorType.Builder(TensorType.Value.DOUBLE).mapped(resolveDimension(reference)).build());
    }

}
