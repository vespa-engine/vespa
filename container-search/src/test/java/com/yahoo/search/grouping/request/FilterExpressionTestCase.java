// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.grouping.request;

import org.junit.jupiter.api.Test;

import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author boeker
 */
public class FilterExpressionTestCase {

    private static FilterExpression parseFilter(String filter) {
        return GroupingOperation.fromString("all(group(foo) filter(" + filter + ") each(output(count())))")
                .getFilterBy();
    }

    @Test
    void transformWithIdentityRetainsFilter() {
        String[] filters = {
                "in(category, \"foo\", \"bar\")",
                "in(foo, \"23\", \"def\") or istrue(my_bool_attribute)",
                "range(1990, 2012, year) and range(1800, 3012, year, true, true)",
                "(regex(\"bar.*\", some_field) or regex(\"baz.*\", other_field)) and not regex(\".*foo\", some_field)"
        };

        for (String filter : filters) {
            FilterExpression ex = parseFilter(filter);
            assertSame(ex, ex.transform(UnaryOperator.identity()));
        }
    }

    @Test
    void transformOnlyCopiesChangedSubtrees() {
        String before = "(regex(\"bar.*\", some_field) or regex(\"baz.*\", other_field)) and not regex(\".*foo\", some_field)";
        String after =  "(regex(\"bar.*\", some_field) or istrue(my_bool_attribute)) and not regex(\".*foo\", some_field)";
        FilterExpression replacement = parseFilter("istrue(my_bool_attribute)");

        AndPredicate expression = (AndPredicate) parseFilter(before);
        OrPredicate or = (OrPredicate) expression.getArgs().get(0);
        NotPredicate not = (NotPredicate) expression.getArgs().get(1);
        AndPredicate result = (AndPredicate) expression.transform(e -> e == or.getArgs().get(1) ? replacement : e);

        // The expression is unchanged, i.e., is still "before"
        assertEquals(parseFilter(before).toString(), expression.toString());
        // The result is now the same as "after"
        assertEquals(parseFilter(after).toString(), result.toString());

        // Verify that sub-FilterExpressions that did not have to be re-created are not re-created
        // Both use the same RegexExpression as the first argument to the OrPredicate
        OrPredicate newOr = (OrPredicate) result.getArgs().get(0);
        assertSame(or.getArgs().get(0), newOr.getArgs().get(0));
        // Result uses the replacement FilterExpression
        assertSame(replacement, newOr.getArgs().get(1));
        // Both use the same NotPredicate
        assertSame(not, result.getArgs().get(1));
    }

    private static class AndOrSwapper implements UnaryOperator<FilterExpression> {

        @Override
        public FilterExpression apply(FilterExpression filterExpression) {
            if (filterExpression instanceof AndPredicate and) {
                return new OrPredicate(and.getArgs().stream().map(arg -> arg.transform(this)).toList());
            } else if (filterExpression instanceof OrPredicate or) {
                return new AndPredicate(or.getArgs().stream().map(arg -> arg.transform(this)).toList());
            }

            return filterExpression;
        }
    }

    @Test
    void transformWithAndOrSwapperSwapsAndAndOr() {
        String before = "(regex(\"bar.*\", some_field) or regex(\"baz.*\", other_field)) and not regex(\".*foo\", some_field)";
        String after = "(regex(\"bar.*\", some_field) and regex(\"baz.*\", other_field)) or not regex(\".*foo\", some_field)";

        FilterExpression beforeEx = parseFilter(before);
        FilterExpression afterEx = parseFilter(after);
        assertEquals(afterEx.toString(), beforeEx.transform(new AndOrSwapper()).toString());

    }

    private static class NotRemover implements UnaryOperator<FilterExpression> {

        @Override
        public FilterExpression apply(FilterExpression filterExpression) {
            if (filterExpression instanceof NotPredicate not) {
                return not.getExpression().transform(this);
            }

            return filterExpression;
        }
    }

    @Test
    void transformWithNotRemoverRemovesNots() {
        String before = "(not ((not not not regex(\"bar.*\", some_field)) or regex(\"baz.*\", other_field))) and not regex(\".*foo\", some_field)";
        String after = "(regex(\"bar.*\", some_field) or regex(\"baz.*\", other_field)) and regex(\".*foo\", some_field)";

        FilterExpression beforeEx = parseFilter(before);
        FilterExpression afterEx = parseFilter(after);
        assertEquals(afterEx.toString(), beforeEx.transform(new NotRemover()).toString());

    }
}
