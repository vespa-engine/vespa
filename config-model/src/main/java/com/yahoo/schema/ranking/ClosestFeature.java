// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.ranking.features.FeatureNames;
import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.searchlib.rankingexpression.rule.ExpressionNode;
import com.yahoo.searchlib.rankingexpression.rule.ReferenceNode;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The closest rank feature.
 *
 * @author bratseth
 */
public class ClosestFeature extends TypedRankFeature {

    @Override
    public String name() { return "closest"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        ExpressionNode argument = argument(0, reference);
        if (argument == null || reference.arguments().size() > 2)
            throw new IllegalArgumentException(reference.name() + " must have one or two arguments");
        // note: the second argument is the label of a NN operator, so not used here.
        if (argument instanceof ReferenceNode argRefNode) {
            var argRef = argRefNode.reference();
            if (argRef.isIdentifier()) {
                var attrFeature = FeatureNames.asAttributeFeature(argRef.name());
                TensorType attrTT = featureTypes.get(attrFeature);
                if (attrTT != null && attrTT.rank() > 0) {
                    TensorType mapped = attrTT.mappedSubtype();
                    if (mapped.rank() > 0) {
                        return Optional.of(mapped);
                    } else {
                        throw new IllegalArgumentException("Unexpected tensor type " + attrTT + " for " + attrFeature + " used by " + reference);
                    }
                }
            }
        }
        throw new IllegalArgumentException("The first argument of " + reference.name() +
                                           " must be the name of a tensor attribute, not " + argument);
    }

}
