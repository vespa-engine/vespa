// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.grouping.request;

import com.yahoo.api.annotations.Beta;
import com.yahoo.text.Text;

import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Represents a logical negation (NOT) of a filter expression used to exclude grouping elements.
 *
 * @author johsol
 */
@Beta
public class NotPredicate extends FilterExpression {

    private final FilterExpression expression;

    public NotPredicate(FilterExpression expression) {
        Objects.requireNonNull(expression, "Expression cannot be null");
        this.expression = expression;
    }

    public FilterExpression getExpression() {
        return expression;
    }

    @Override
    public String toString() {
        return Text.format("(not %s)", expression);
    }

    @Override
    public FilterExpression copy() {
        return new NotPredicate(expression.copy());
    }

    @Override
    public FilterExpression transform(UnaryOperator<FilterExpression> op) {
        FilterExpression result = op.apply(this);
        if (result != this) {
            return result;
        }
        FilterExpression transformedExpression = expression.transform(op);
        // If the child is unchanged, we can just return this object.
        return transformedExpression == expression ? this : new NotPredicate(transformedExpression);
    }

    @Override
    public void visitExpressions(ExpressionVisitor visitor) {
        expression.visitExpressions(visitor);
    }
}
