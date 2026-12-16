// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.searchlib.rankingexpression.rule.ExpressionNode;
import com.yahoo.searchlib.rankingexpression.rule.ReferenceNode;
import com.yahoo.tensor.TensorType;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The elementwise rank feature.
 *
 * @author bratseth
 */
public class ElementwiseFeature extends TypedRankFeature {

    @Override
    public String name() { return "elementwise"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        // (feature, dimension[, celltype])
        if (reference.arguments().size() < 2 || reference.arguments().size() > 3)
            throw new IllegalArgumentException(reference + " must have two or three arguments");
        ExpressionNode feature = argument(0, reference);
        var cellType = TensorType.Value.DOUBLE;
        if (argument(2, reference) != null)
            cellType = TensorType.Value.fromId(argument(2, reference).toString());
        else if (isElementwiseMatches(feature))
            cellType = TensorType.Value.FLOAT;
        validateElementwiseMatches(feature, elementwiseMatchesFields);
        return Optional.of(new TensorType.Builder(cellType).mapped(dimensionArgument(1, reference)).build());
    }

    private static boolean isElementwiseMatches(ExpressionNode arg0) {
        return arg0 instanceof ReferenceNode arg0ref && arg0ref.reference().name().equals("matches");
    }

    /** Validates that elementwise(matches(field),...) refers to an array of struct or map field */
    private static void validateElementwiseMatches(ExpressionNode arg0, Optional<Set<String>> elementwiseMatchesFields) {
        if ( ! isElementwiseMatches(arg0)) return;
        var matches = ((ReferenceNode)arg0).reference();
        if (matches.arguments().size() != 1 || matches.output() != null)
            throw new IllegalArgumentException("matches must have exactly one argument, naming " +
                                               "an array of struct or map field");
        if (elementwiseMatchesFields.isEmpty()) return;
        String fieldName = matches.arguments().expressions().get(0).toString();
        if ( ! elementwiseMatchesFields.get().contains(fieldName))
            throw new IllegalArgumentException("field '" + fieldName + "' is not an array of struct or map field");
    }

}
