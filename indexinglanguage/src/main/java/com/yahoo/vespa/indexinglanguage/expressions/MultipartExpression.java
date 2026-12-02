// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.indexinglanguage.expressions;

import com.yahoo.document.ArrayDataType;
import com.yahoo.document.DataType;
import com.yahoo.document.datatypes.Array;
import com.yahoo.document.datatypes.FieldValue;
import com.yahoo.vespa.indexinglanguage.ExpressionConverter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Combines the values of its expressions into one multipart value, an array of parts: 'expression1, expression2'.
 * The array type is always {@code array<any>}, also when all parts have the same type.
 * So a multipart value differs from an {@code array<string>} value, which embed reads as separate values.
 *
 * @author glebashnik
 */
public final class MultipartExpression extends ExpressionList<Expression> {

    private static final ArrayDataType valueType = new ArrayDataType(AnyDataType.instance);

    public MultipartExpression(Collection<? extends Expression> expressions) {
        super(expressions);
    }

    static boolean isMultipartType(DataType type) {
        return type instanceof ArrayDataType array && array.getNestedType() instanceof AnyDataType;
    }

    @Override
    public boolean requiresInput() {
        return expressions().stream().anyMatch(expression -> expression.requiresInput());
    }

    @Override
    public MultipartExpression convertChildren(ExpressionConverter converter) {
        return new MultipartExpression(convertChildList(converter));
    }

    @Override
    public DataType setInputType(DataType inputType, TypeContext context) {
        super.setInputType(inputType, context);
        List<DataType> partTypes = new ArrayList<>(expressions().size());
        for (var expression : expressions())
            partTypes.add(expression.setInputType(inputType, context));
        var multipartType = new MultipartDataType(partTypes);
        super.setOutputType(multipartType, context);
        return multipartType;
    }

    @Override
    public DataType setOutputType(DataType outputType, TypeContext context) {
        if (outputType != null && ! (outputType instanceof MultipartDataType))
            throw new VerificationException(this, "Required to produce " + outputType.getName() +
                                                  ", but this produces a multipart input");
        var multipart = (MultipartDataType)outputType;
        if (multipart != null && multipart.partTypes().size() != expressions().size())
            throw new VerificationException(this, "This has " + expressions().size() + " parts, " +
                                                  "but the required number of parts is " + multipart.partTypes().size());
        super.setOutputType(outputType, context);
        DataType inputType = AnyDataType.instance;
        for (int i = 0; i < expressions().size(); i++) {
            DataType partType = multipart == null ? null : multipart.partTypes().get(i);
            inputType = leastGeneralOf(inputType, expressions().get(i).setOutputType(partType, context));
        }
        return inputType;
    }

    @Override
    @SuppressWarnings({ "unchecked", "rawtypes" })
    protected void doExecute(ExecutionContext context) {
        FieldValue input = context.getCurrentValue();
        Array parts = valueType.createFieldValue();
        for (Expression expression : this) {
            FieldValue part = context.setCurrentValue(input).execute(expression).getCurrentValue();
            if (part == null) {
                // The other part alone is another input than the statement declares.
                // A statement which accepts the other part alone gives the missing part a value, as in (input title || "").
                context.setCurrentValue(null);
                return;
            }
            parts.add(part);
        }
        context.setCurrentValue(parts);
    }

    /**
     * Fails if the value of the given expression comes from a multipart input.
     * A multipart input only has a meaning for an expression which consumes it, such as embed.
     * So an expression must not discard a value which comes from a multipart input.
     *
     * @param where where the expression which consumes the multipart input must be, or an empty string
     */
    static void verifyDiscardedValueIsNotMultipart(Expression expression, String where) {
        MultipartExpression multipart = multipartGivingValueOf(expression);
        if (multipart != null)
            throw new VerificationException(multipart, "A multipart input must be followed by an expression " +
                                                        "which consumes it, such as embed" + where);
    }

    /** Returns the multipart input whose values the given expression passes on, or null if there is none. */
    private static MultipartExpression multipartGivingValueOf(Expression expression) {
        if (expression instanceof MultipartExpression multipart)
            return multipart;
        if (expression instanceof ParenthesisExpression parenthesis)
            return multipartGivingValueOf(parenthesis.getInnerExpression());
        if (expression instanceof StatementExpression statement && ! statement.expressions().isEmpty())
            return multipartGivingValueOf(statement.expressions().get(statement.expressions().size() - 1));
        // The value of for_each holds the value of its body for each element
        if (expression instanceof ForEachExpression forEach)
            return multipartGivingValueOf(forEach.getInnerExpression());
        if (expression instanceof ChoiceExpression choice) {
            for (var alternative : choice.expressions()) {
                MultipartExpression multipart = multipartGivingValueOf(alternative);
                if (multipart != null) return multipart;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return expressions().stream().map(Expression::toString).collect(Collectors.joining(", "));
    }

    @Override
    public boolean equals(Object obj) {
        return super.equals(obj) && obj instanceof MultipartExpression;
    }

}
