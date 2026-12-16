// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The bm25_for_labels rank feature.
 *
 * @author bratseth
 */
public class Bm25ForLabelsFeature extends TypedRankFeature {

    @Override
    public String name() { return "bm25_for_labels"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        if (reference.isIdentifier()) return Optional.empty();
        if (reference.arguments().size() != 1)
            throw new IllegalArgumentException(reference.name() + " must have one argument");
        TypedRankFeature.requireOnlyOutput(reference, "score");
        return Optional.of(new TensorType.Builder(TensorType.Value.FLOAT).mapped("label").build());
    }

    @Override
    public boolean requiresArguments() { return true; }

}
