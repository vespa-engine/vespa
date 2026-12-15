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
 * The elementwise rank feature.
 *
 * @author bratseth
 */
public class ElementwiseFeature extends TypedRankFeature {

    @Override
    public String name() { return "elementwise"; }

    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        var cellType = TensorType.Value.DOUBLE;
        if (argument(1, reference) == null || reference.arguments().size() > 3) // required to name the dimension
            throw new IllegalArgumentException(reference + " must have two or three arguments");
        if (argument(2, reference) != null)
            cellType = TensorType.Value.fromId(argument(2, reference).toString());
        else if (isElementwiseMatches(argument(0, reference)))
            cellType = TensorType.Value.FLOAT;
        validateElementwiseMatches(argument(0, reference), elementwiseMatchesFields);
        return Optional.of(new TensorType.Builder(cellType).mapped(dimensionFromArg1(reference)).build());
    }

    private static boolean isElementwiseMatches(ExpressionNode arg0) {
        return arg0 instanceof ReferenceNode arg0ref && arg0ref.reference().name().equals("matches");
    }

    /** Validates that elementwise(matches(field),...) refers to an array of struct or map field */
    private void validateElementwiseMatches(ExpressionNode arg0, Optional<Set<String>> elementwiseMatchesFields) {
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

    protected String dimensionFromArg1(Reference reference) {
        // fill dimension from second argument if present:
        var arg1 = argument(1, reference);
        if (arg1 != null) {
            if ((arg1 instanceof NameNode) ||
                (arg1 instanceof ReferenceNode ref1 && ref1.reference().isIdentifier())) {
                return arg1.toString();
            } else  {
                throw new IllegalArgumentException("The second argument of " + reference.name() +
                                                   " must be a dimension name, not " + arg1);
            }
        }
        throw new IllegalArgumentException("Missing dimension name for " + reference.name());
    }

}
