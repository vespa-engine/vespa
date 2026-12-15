// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The tensorFromLabels rank feature.
 *
 * @author bratseth
 */
public class TensorFromLabelsFeature extends TypedRankFeature {

    @Override
    public String name() { return "tensorFromLabels"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        // TODO: allow different cell types in more cases
        return Optional.of(new TensorType.Builder(TensorType.Value.DOUBLE).mapped(resolveDimension(reference)).build());
    }

}
