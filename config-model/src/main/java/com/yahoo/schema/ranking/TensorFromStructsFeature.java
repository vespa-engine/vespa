// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.ranking.features.FeatureNames;
import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.searchlib.rankingexpression.rule.ReferenceNode;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The tensorFromStructs rank feature.
 *
 * @author bratseth
 */
public class TensorFromStructsFeature extends TypedRankFeature {

    @Override
    public String name() { return "tensorFromStructs"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        int numArgs = reference.arguments().size();
        if (numArgs < 4 || numArgs > 8) {
            throw new IllegalArgumentException(reference + " should have 4-8 arguments, not " + numArgs + ": (attribute(myarray), mykeyfield1[, ...[, mykeyfield5]], myvaluefield, celltype)");
        }
        var argument = argument(0, reference);
        if ( ! (argument instanceof ReferenceNode arg0ref && FeatureNames.isAttributeFeature(arg0ref.reference()))) {
            throw new IllegalArgumentException("Bad first argument of " + reference.name() +
                                               " must be an attribute feature, not " + argument);
        }
        int numKeys = numArgs - 3;
        var cellType = TensorType.Value.fromId(String.valueOf(argument(numArgs - 1, reference)));
        var builder = new TensorType.Builder(cellType);
        for (int i = 0; i < numKeys; i++) {
            builder.mapped(String.valueOf(argument(1 + i, reference)));
        }
        return Optional.of(builder.build());
    }

}
