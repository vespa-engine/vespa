// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.searchlib.rankingexpression.rule.ExpressionNode;
import com.yahoo.searchlib.rankingexpression.rule.NameNode;
import com.yahoo.searchlib.rankingexpression.rule.ReferenceNode;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The tensorFromLabelsWithOffset rank feature.
 *
 * @author bratseth
 */
public class TensorFromLabelsWithOffsetFeature extends TypedRankFeature {

    @Override
    public String name() { return "tensorFromLabelsWithOffset"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        if (reference.arguments().size() != 3)
            throw new IllegalArgumentException(reference + " must have 3 arguments, not " + reference.arguments().size() +
                                               ": (attribute(myarray), label-dimension, offset-dimension)");

        var builder = new TensorType.Builder(TensorType.Value.FLOAT);
        builder.mapped(resolveDimension(reference));
        ExpressionNode arg2 = argument(2, reference);
        if ((arg2 instanceof NameNode) || (arg2 instanceof ReferenceNode ref2 && ref2.reference().isIdentifier())) {
            builder.mapped(arg2.toString());
        } else  {
            throw new IllegalArgumentException("The third argument of " + reference.name() +
                                               " must be a dimension name, not " + arg2);
        }
        return Optional.of(builder.build());
    }

}
