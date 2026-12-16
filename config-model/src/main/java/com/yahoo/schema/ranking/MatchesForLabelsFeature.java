// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The matches_for_labels rank feature.
 *
 * @author bratseth
 */
public class MatchesForLabelsFeature extends TypedRankFeature {

    @Override
    public String name() { return "matches_for_labels"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        if (reference.arguments().size() > 1)
            throw new IllegalArgumentException(reference.name() + " must have zero or one argument");
        requireOnlyOutput(reference, "out");
        return Optional.of(new TensorType.Builder(TensorType.Value.FLOAT).mapped("label").build());
    }

    /** May have no arguments, so a bare identifier is the feature. */
    @Override
    public boolean requiresArguments() { return false; }

}
