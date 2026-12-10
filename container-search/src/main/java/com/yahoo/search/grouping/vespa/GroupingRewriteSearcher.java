// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.grouping.vespa;

import com.yahoo.component.annotation.Inject;
import com.yahoo.component.chain.dependencies.After;
import com.yahoo.component.chain.dependencies.Before;
import com.yahoo.prelude.IndexFacts;
import com.yahoo.processing.IllegalInputException;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.search.Searcher;
import com.yahoo.search.config.ClusterConfig;
import com.yahoo.search.grouping.GroupingRequest;
import com.yahoo.search.grouping.GroupingValidator;
import com.yahoo.search.grouping.request.AttributeFunction;
import com.yahoo.search.grouping.request.AttributeMapLookupValue;
import com.yahoo.search.grouping.request.AttributeValue;
import com.yahoo.search.grouping.request.FastSearchMapDecodeFunction;
import com.yahoo.search.grouping.request.ExpressionVisitor;
import com.yahoo.search.grouping.request.FilterExpression;
import com.yahoo.search.grouping.request.GroupingExpression;
import com.yahoo.search.grouping.request.GroupingOperation;
import com.yahoo.search.grouping.request.InPredicate;
import com.yahoo.search.schema.Field;
import com.yahoo.search.schema.Schema;
import com.yahoo.search.schema.SchemaInfo;
import com.yahoo.search.searchchain.Execution;
import com.yahoo.search.searchchain.PhaseNames;
import com.yahoo.searchlib.document.FastMapSearch;
import com.yahoo.vespa.config.search.AttributesConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import static com.yahoo.search.grouping.GroupingQueryParser.SELECT_PARAMETER_PARSING;

/**
 * Prepares the {@link GroupingRequest} objects of a query for the
 * search cluster this searcher is deployed for.  Unlike {@link
 * GroupingValidator}, this always runs, as the backend depends on it:
 * <ul>
 *   <li>It replaces field aliases used as attribute names by the attribute names they refer to.</li>
 *   <li>In indexed mode, it sets the value type of each fast map
 *       lookup ({@code fastsearchmap.decode}), resolved from the
 *       schemas in this cluster that the query searches.</li>
 *   <li>In streaming mode, it rejects fast map lookups, which the
 *       streaming backend cannot evaluate.</li>
 * </ul>
 * It runs after {@link GroupingValidator} and before {@link
 * GroupingExecutor}, so that it also sees grouping requests added by
 * searchers running before validation.
 * Invalid requests are signaled by throwing {@link IllegalInputException}.
 *
 * @author arnej27959
 */
@Before({ GroupingExecutor.COMPONENT_NAME, PhaseNames.BACKEND })
@After({ SELECT_PARAMETER_PARSING, GroupingValidator.GROUPING_VALIDATED })
public class GroupingRewriteSearcher extends Searcher {

    private final Set<String> attributes;
    private final String clusterName;
    private final boolean streamingMode;

    /**
     * Constructs a new instance of this searcher.
     *
     * @param clusterConfig    the config for the cluster that this searcher is deployed for
     * @param attributesConfig the attributes available in that cluster
     */
    @Inject
    public GroupingRewriteSearcher(ClusterConfig clusterConfig, AttributesConfig attributesConfig) {
        streamingMode = (clusterConfig.indexMode() == ClusterConfig.IndexMode.Enum.STREAMING);
        clusterName = clusterConfig.clusterName();
        attributes = attributesConfig.attribute().stream().map(AttributesConfig.Attribute::name).collect(Collectors.toSet());
    }

    @Override
    public Result search(Query query, Execution execution) {
        visitExpressions(query, new FieldAliasResolver(query, execution.context().getIndexFacts()));
        if (streamingMode)
            visitExpressions(query, new StreamingRejecter());
        else {
            visitExpressions(query, new FastMapLookupResolver(query, execution.context().schemaInfo()));
            transformFilters(query, new FastMapInPredicateEncoder());
        }
        return execution.search(query);
    }

    private static void visitExpressions(Query query, ExpressionVisitor visitor) {
        for (GroupingRequest req : query.getSelect().getGrouping())
            req.getRootOperation().visitExpressions(visitor);
    }

    private static void transformFilters(Query query, UnaryOperator<FilterExpression> operator) {
        for (GroupingRequest req : query.getSelect().getGrouping()) {
            transformFiltersHelper(req.getRootOperation(), operator);
        }
    }

    private static void transformFiltersHelper(GroupingOperation op, UnaryOperator<FilterExpression> operator) {
        FilterExpression filter = op.getFilterBy();
        if (filter != null)
            op.setFilterBy(filter.transform(operator));
        for (GroupingOperation child : op.getChildren())
            transformFiltersHelper(child, operator);
    }

    /**
     * Replaces field aliases used as attribute names by the attribute names they refer to, as only the container
     * knows about aliases. The expression image is kept, so result labels stay as written in the request.
     */
    private class FieldAliasResolver implements ExpressionVisitor {
        private final Query query;
        private final IndexFacts indexFacts;
        private IndexFacts.Session session = null; // created on first use, as most names are attribute names

        FieldAliasResolver(Query query, IndexFacts indexFacts) {
            this.query = query;
            this.indexFacts = indexFacts;
        }

        @Override
        public void visitExpression(GroupingExpression exp) {
            if (exp instanceof AttributeMapLookupValue) return; // addresses the key and value attributes directly
            if (exp instanceof AttributeValue value)
                value.setAttributeName(attributeName(value.getAttributeName()));
            else if (exp instanceof AttributeFunction function)
                function.setAttributeName(attributeName(function.getAttributeName()));
        }

        private String attributeName(String name) {
            if (attributes.contains(name)) return name;
            if (session == null) session = indexFacts.newSession(query);
            return session.getCanonicName(name);
        }
    }

    /**
     * Sets the value type of each fast map lookup, from the schemas of this cluster that the query searches.
     * The value type is serialized to the backend, so it must be the same in all those schemas.
     */
    private class FastMapLookupResolver implements ExpressionVisitor {
        private final Query query;
        private final SchemaInfo schemaInfo;
        private List<Schema> searchedSchemas = null; // resolved on first use, as most grouping has no fast map lookups

        FastMapLookupResolver(Query query, SchemaInfo schemaInfo) {
            this.query = query;
            this.schemaInfo = schemaInfo;
        }

        private List<Schema> searchedSchemas() {
            if (searchedSchemas == null) {
                var cluster = schemaInfo.clusters().get(clusterName);
                if (cluster != null) {
                    Set<String> clusterSchemas = cluster.schemas();
                    searchedSchemas = schemaInfo.newSession(query).schemas().stream()
                            .filter(s -> clusterSchemas.contains(s.name()))
                            .toList();
                } else {
                    searchedSchemas = List.of();
                }
            }
            return searchedSchemas;
        }

        @Override
        public void visitExpression(GroupingExpression exp) {
            if (exp instanceof FastSearchMapDecodeFunction function)
                function.setValueType(resolveValueType(function));
        }

        private Field.Type resolveValueType(FastSearchMapDecodeFunction function) {
            if ( ! attributes.contains(function.getAttributeName()))
                throw unavailable(function);
            var typesBySchema = new TreeMap<String, Field.Type>();
            for (Schema schema : searchedSchemas()) {
                Field field = schema.fields().get(function.getFieldName());
                if (field == null) continue;
                field.fastMapSearch(function.getLookupName())
                     .ifPresent(fastMap -> typesBySchema.put(schema.name(), fastMap.valueType()));
            }
            if (typesBySchema.isEmpty())
                throw unavailable(function);
            if (typesBySchema.values().stream().distinct().count() > 1)
                throw new IllegalInputException("Grouping request references fast map lookup '" + function.getName() +
                                                "', which has different value types in the schemas searched in cluster '" +
                                                clusterName + "': " + typesBySchema +
                                                ". Restrict the query to schemas with the same value type.");
            Field.Type type = typesBySchema.firstEntry().getValue();
            if ( ! isDecodable(type))
                throw new IllegalInputException("Grouping request references fast map lookup '" + function.getName() +
                                                "', whose values of type " + type + " cannot be decoded.");
            return type;
        }

        private IllegalInputException unavailable(FastSearchMapDecodeFunction function) {
            return new IllegalInputException("Grouping request references fast map lookup '" + function.getName() +
                                             "' which is not available in cluster '" + clusterName + "'.");
        }

        private static boolean isDecodable(Field.Type type) {
            return switch (type.kind()) {
                case INT, LONG, FLOAT, DOUBLE, STRING -> true;
                default -> false;
            };
        }

    }

    /**
     * Optimizes usages of InPredicate with a FastSearchMapDecodeFunction by removing the FastSearchMapDecodeFunction
     * and encoding the arguments of the InPredicate in the correct fast-search-map-field format instead.
     * Then, the backend does not have to decode the entries of a fast-search map field and can instead compare the
     * encoded entries instead.
     */
    private static class FastMapInPredicateEncoder implements UnaryOperator<FilterExpression> {
        private static String encodeArg(String arg, String separator, Field.Type.Kind kind) {
            if (arg.contains(FastMapSearch.keyValueSeparator())) {
                // The special separator value was smuggled into the argument
                return null;
            }
            int pos = arg.indexOf(separator);
            if (pos < 0 || pos != arg.lastIndexOf(separator)) {
                // Separator does not occur in arg or appears multiple times
                return null;
            }
            String key = arg.substring(0, pos);
            String value = arg.substring(pos + separator.length());

            if (kind == Field.Type.Kind.STRING) {
                return FastMapSearch.toKeyValueTerm(key, value);
            } else if (kind == Field.Type.Kind.INT) {
                int parsedValue;
                try {
                    parsedValue = Integer.parseInt(value);
                } catch (NumberFormatException exception) {
                    return null;
                }
                // Check if the value was the canonical representation
                if (Integer.toString(parsedValue).equals(value)) {
                    return FastMapSearch.toKeyValue8Term(key, parsedValue);
                } else {
                    return null;
                }
            } else if (kind == Field.Type.Kind.LONG) {
                long parsedValue;
                try {
                    parsedValue = Long.parseLong(value);
                } catch (NumberFormatException exception) {
                    return null;
                }
                // Check if the value was the canonical representation
                if (Long.toString(parsedValue).equals(value)) {
                    return FastMapSearch.toKeyValue16Term(key, parsedValue);
                } else {
                    return null;
                }
            } else {
                // Unsupported type, return null and do not encode
                return null;
            }
        }

        private static InPredicate encodeInPredicate(InPredicate inPredicate) {
            if (inPredicate.getExpression() instanceof FastSearchMapDecodeFunction fastSearchMapDecodeFunction) {
                String separator = fastSearchMapDecodeFunction.getSeparator();

                // The value type was filled in by the FastMapLookupResolver before
                Optional<Field.Type> valueType = fastSearchMapDecodeFunction.getValueType();
                // Only encode strings for now. We could do the same for numbers and the excess-hex encoding.
                if (!separator.isEmpty() && valueType.isPresent()) {
                    Field.Type.Kind kind = valueType.get().kind();
                    List<String> encodedArgs = new ArrayList<>(inPredicate.getArgs().size());
                    for (String arg : inPredicate.getArgs()) {
                        String encodedArg = encodeArg(arg, separator, kind);
                        if (encodedArg == null) {
                            // Return unchanged InPredicate since we failed to encode it
                            return inPredicate;
                        }
                        encodedArgs.add(encodedArg);
                    }
                    return new InPredicate(new AttributeValue(fastSearchMapDecodeFunction.getAttributeName()), encodedArgs);
                }
            }

            // Just return the unchanged InPredicate if we cannot encode it
            return inPredicate;
        }

        @Override
        public FilterExpression apply(FilterExpression filterExpression) {
            if (filterExpression instanceof InPredicate inPredicate) {
                return encodeInPredicate(inPredicate);
            }

            return filterExpression;
        }
    }

    /**
     * Rejects expressions that the streaming search backend cannot evaluate.
     * This happens even when validation is disabled, as such expressions would otherwise
     * fail mysterously in the backend.
     */
    private class StreamingRejecter implements ExpressionVisitor {

        @Override
        public void visitExpression(GroupingExpression exp) {
            if (exp instanceof FastSearchMapDecodeFunction function) {
                throw new IllegalInputException("Grouping request references fast map lookup '" + function.getName() +
                                                "', but fastsearchmap.decode is not supported in streaming mode (cluster '" +
                                                clusterName + "').");
            }
        }
    }

}
