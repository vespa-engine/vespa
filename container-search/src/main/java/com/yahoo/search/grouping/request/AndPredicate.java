// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.grouping.request;

import com.yahoo.api.annotations.Beta;

import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * Represents a logical conjunction (AND) of filter expressions used to match grouping elements.
 *
 * @author johsol
 */
@Beta
public class AndPredicate extends FilterExpression {
    private final List<FilterExpression> args;

    public AndPredicate(List<FilterExpression> args) {
        if (args == null || args.size() < 2) {
            throw new IllegalArgumentException("AndPredicate requires args to contain at least two elements.");
        }
        this.args = args;
    }

    public List<FilterExpression> getArgs() {
        return args;
    }

    @Override
    public String toString() {
        return "(" + args.stream()
                .map(Object::toString)
                .collect(Collectors.joining(" and ")) + ")";
    }

    @Override
    public FilterExpression copy() {
        return new AndPredicate(args.stream().map(FilterExpression::copy).toList());
    }

    @Override
    public FilterExpression transform(UnaryOperator<FilterExpression> op) {
        FilterExpression result = op.apply(this);
        if (result != this) {
            return result;
        }
        List<FilterExpression> transformedArgs = transformChildren(args, op);
        // If the list is unchanged, we can just return this object.
        return transformedArgs == args ? this : new AndPredicate(transformedArgs);
    }

    @Override
    public void visitExpressions(ExpressionVisitor visitor) {
        for (FilterExpression arg : args) {
            arg.visitExpressions(visitor);
        }
    }
}
