// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.grouping.request;

import com.yahoo.api.annotations.Beta;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Represents the filter expression for a {@link GroupingOperation}.
 *
 * @author bjorncs
 */
@Beta
public abstract class FilterExpression {
    // Force subclasses to override toString() as it's used for serializing a GroupingOperation instance to string :(
    public abstract String toString();

    /** Returns a deep copy of this */
    public abstract FilterExpression copy();

    /**
     * Builds a transformed FilterExpression tree by recursively applying the given operator in a top-down fashion.
     * If the operator leaves a FilterExpression unchanged, i.e., returns the object it was passed,
     * then the operator is recursively applied to all sub-FilterExpressions.
     * Otherwise, the changed FilterExpression is returned.
     * */
    public abstract FilterExpression transform(UnaryOperator<FilterExpression> op);

    /**
     * Package-private helper for implementing transform() when a FilterExpression has sub-FilterExpressions
     * Makes it easy to return the original FilterExpression in transform() when no child was changed.
     * */
    static List<FilterExpression> transformChildren(List<FilterExpression> children, UnaryOperator<FilterExpression> op) {
        List<FilterExpression> transformed = children.stream().map(exp -> exp.transform(op)).toList();
        for (int i = 0; i < children.size(); i++) {
            if (transformed.get(i) != children.get(i)) {
                return transformed;
            }
        }
        return children;
    }

    /**
     * Recursively calls {@link GroupingExpression#visit(ExpressionVisitor)} on all {@link GroupingExpression} objects
     * in this filter and in all of its nested operations.
     *
     * @param visitor The visitor to call.
     */
    public abstract void visitExpressions(ExpressionVisitor visitor);
}
