// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.grouping.vespa;

import com.yahoo.component.chain.Chain;
import com.yahoo.javacc.UnicodeUtilities;
import com.yahoo.prelude.Index;
import com.yahoo.prelude.IndexFacts;
import com.yahoo.prelude.IndexModel;
import com.yahoo.prelude.SearchDefinition;
import com.yahoo.search.Query;
import com.yahoo.search.Searcher;
import com.yahoo.search.config.ClusterConfig;
import com.yahoo.search.grouping.GroupingRequest;
import com.yahoo.search.grouping.GroupingValidator;
import com.yahoo.search.grouping.request.AttributeFunction;
import com.yahoo.search.grouping.request.AttributeValue;
import com.yahoo.search.grouping.request.FastSearchMapDecodeFunction;
import com.yahoo.search.grouping.request.FilterExpression;
import com.yahoo.search.grouping.request.GroupingOperation;
import com.yahoo.search.schema.Cluster;
import com.yahoo.search.schema.Field;
import com.yahoo.search.schema.Schema;
import com.yahoo.search.schema.SchemaInfo;
import com.yahoo.search.searchchain.Execution;
import com.yahoo.searchlib.document.FastMapSearch;
import com.yahoo.vespa.config.search.AttributesConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author arnej27959
 */
public class GroupingRewriteSearcherTestCase {

    private static final String FAST_MAP_GROUPING = "all(group(fastsearchmap.decode(map.lookup)) each(output(count())))";

    @Test
    void fast_map_lookup_value_type_is_resolved() {
        for (String type : List.of("int", "long", "float", "double", "string")) {
            var schemaInfo = schemaInfo(schemaWithLookup("one", type));
            assertEquals(Field.Type.from(type), resolvedValueType(schemaInfo, createQuery(FAST_MAP_GROUPING)));
        }
        var query = createQuery("all(group(fastsearchmap.decode(map.lookup, \": \")) each(output(count())))");
        assertEquals(Field.Type.from("int"), resolvedValueType(schemaInfo(schemaWithLookup("one", "int")), query));
    }

    @Test
    void fast_map_lookup_value_type_is_resolved_whether_or_not_validation_is_enabled() {
        for (boolean validate : List.of(true, false)) {
            var query = createQuery(FAST_MAP_GROUPING);
            query.properties().set(GroupingValidator.PARAM_ENABLED, validate);
            runWithValidator(ClusterConfig.IndexMode.Enum.INDEX, schemaInfo(schemaWithLookup("one", "long")), query);
            assertEquals(Field.Type.from("long"), valueTypeOf(query));
        }
    }

    @Test
    void unavailable_fast_map_lookup_throws() {
        var schemaInfo = schemaInfo(schemaWithLookup("one", "int"));
        assertFastMapLookupRejected("Grouping request references fast map lookup 'map.other' which is not available in cluster 'myCluster'.",
                                    schemaInfo, createQuery("all(group(fastsearchmap.decode(map.other)) each(output(count())))"));
        // The lookup attribute is missing, as for an imported field
        var query = createQuery(FAST_MAP_GROUPING);
        var exception = assertThrows(IllegalArgumentException.class,
                                     () -> rewriteGrouping(ClusterConfig.IndexMode.Enum.INDEX,
                                                           new AttributesConfig(new AttributesConfig.Builder()),
                                                           schemaInfo, query));
        assertEquals("Grouping request references fast map lookup 'map.lookup' which is not available in cluster 'myCluster'.",
                     exception.getMessage());
        // No schema in the cluster has the lookup
        assertFastMapLookupRejected("Grouping request references fast map lookup 'map.lookup' which is not available in cluster 'myCluster'.",
                                    schemaInfo(new Schema.Builder("one").build()), createQuery(FAST_MAP_GROUPING));
    }

    @Test
    void fast_map_lookup_with_undecodable_value_type_throws() {
        assertFastMapLookupRejected("Grouping request references fast map lookup 'map.lookup', whose values of type BYTE cannot be decoded.",
                                    schemaInfo(schemaWithLookup("one", "byte")), createQuery(FAST_MAP_GROUPING));
    }

    @Test
    void fast_map_lookup_must_have_same_value_type_in_schemas_searched() {
        var schemaInfo = schemaInfo(schemaWithLookup("one", "int"), schemaWithLookup("two", "int"),
                                    schemaWithLookup("three", "long"), new Schema.Builder("four").build());
        assertFastMapLookupRejected("Grouping request references fast map lookup 'map.lookup', which has different value " +
                                    "types in the schemas searched in cluster 'myCluster': {one=INT, three=LONG, two=INT}. " +
                                    "Restrict the query to schemas with the same value type.",
                                    schemaInfo, createQuery(FAST_MAP_GROUPING));
        assertEquals(Field.Type.from("long"), resolvedValueType(schemaInfo, restricted(createQuery(FAST_MAP_GROUPING), "three")));
        assertEquals(Field.Type.from("int"), resolvedValueType(schemaInfo, restricted(createQuery(FAST_MAP_GROUPING), "one", "two", "four")));
    }

    @Test
    void fast_map_lookup_value_type_is_resolved_from_schemas_in_this_cluster_only() {
        var schemaInfo = new SchemaInfo(List.of(schemaWithLookup("one", "int"), schemaWithLookup("elsewhere", "long")),
                                        List.of(new Cluster.Builder("myCluster").addSchema("one").build(),
                                                new Cluster.Builder("otherCluster").addSchema("elsewhere").build()));
        assertEquals(Field.Type.from("int"), resolvedValueType(schemaInfo, createQuery(FAST_MAP_GROUPING)));
    }

    @Test
    void grouping_without_fast_map_lookup_is_passed_through() {
        for (var indexMode : List.of(ClusterConfig.IndexMode.Enum.INDEX, ClusterConfig.IndexMode.Enum.STREAMING)) {
            var query = createQuery("all(group(foo) each(output(max(bar))))");
            rewriteGrouping(indexMode, new AttributesConfig(new AttributesConfig.Builder()), SchemaInfo.empty(), query);
            assertEquals(1, query.getSelect().getGrouping().size());
        }
    }

    @Test
    void fast_map_lookup_throws_in_streaming_mode() {
        for (boolean validate : List.of(true, false)) {
            var query = createQuery(FAST_MAP_GROUPING);
            query.properties().set(GroupingValidator.PARAM_ENABLED, validate);
            var exception = assertThrows(IllegalArgumentException.class,
                                         () -> runWithValidator(ClusterConfig.IndexMode.Enum.STREAMING,
                                                                schemaInfo(schemaWithLookup("one", "int")), query));
            assertEquals("Grouping request references fast map lookup 'map.lookup', but fastsearchmap.decode " +
                         "is not supported in streaming mode (cluster 'myCluster').",
                         exception.getMessage());
        }
    }

    // Check that the grouping expression is rewritten as expected
    private static void assertGroupingRewritten(String valueType, String expectedGroupingExpression, String groupingExpression) {
        var query = createQuery(groupingExpression);
        rewriteGrouping(ClusterConfig.IndexMode.Enum.INDEX, createFastMapLookupConfig(), schemaInfo(schemaWithLookup("one", valueType)), query);
        assertEquals(1, query.getSelect().getGrouping().size());
        assertEquals(expectedGroupingExpression, query.getSelect().getGrouping().get(0).toString());
    }

    // Check that the filter expression is rewritten as expected
    private static void assertFilterRewritten(String valueType, String expectedFilterExpression, String filterExpression) {
        String[] groupingExpressions = {
            "all(group(foo) filter(%s) each(output(max(bar))))",
            "all(group(foo) each(group(bar) filter(%s) each(output(count()))))",
            "all(group(foo) filter(%1$s) each(group(bar) filter(%1$s) each(output(count()))))"
        };
        for (String groupingExpression : groupingExpressions) {
            assertGroupingRewritten(valueType, groupingExpression.formatted(expectedFilterExpression),
                                               groupingExpression.formatted(filterExpression));
        }
    }

    // Check that the filterExpression is not touched by the rewrite: it should still be the same object
    private static void assertFilterUnchangedByRewrite(String valueType, String filterExpression) {
        String groupingExpression = "all(group(foo) filter(%s) each(output(max(bar))))";
        var query = createQuery(groupingExpression.formatted(filterExpression));
        assertEquals(1, query.getSelect().getGrouping().size());
        FilterExpression before = query.getSelect().getGrouping().get(0).getRootOperation().getFilterBy();
        String beforeString = before.toString();

        rewriteGrouping(ClusterConfig.IndexMode.Enum.INDEX, createFastMapLookupConfig(), schemaInfo(schemaWithLookup("one", valueType)), query);
        assertEquals(1, query.getSelect().getGrouping().size());
        FilterExpression after = query.getSelect().getGrouping().get(0).getRootOperation().getFilterBy();
        String afterString = after.toString();
        // Check that the filter object is still the same object
        assertSame(before, after);
        // And that it serializes to the same string as before
        assertEquals(beforeString, afterString);
    }

    private static String keyValuePair(String key, String value) {
        return UnicodeUtilities.quote(FastMapSearch.toKeyValueTerm(key, value), '"');
    }

    private static String keyValue8Pair(String key, int value) {
        return UnicodeUtilities.quote(FastMapSearch.toKeyValue8Term(key, value), '"');
    }

    private static String keyValue16Pair(String key, long value) {
        return UnicodeUtilities.quote(FastMapSearch.toKeyValue16Term(key, value), '"');
    }

    private static void assertRewritten(String valueType, String[] in, String[] encoded) {
        String filterUnrelated = "(%s and in(map.key, \"foo\") and regex(\"bar.*\", some_field))";
        String filterOr = "(%s or %s)";
        String filterAnd = "(%s and %s)";
        String filterAndComplex = "((%s or %s) and (%s or %s))";
        String filterNotComplex = "(not ((%s and %s) or ((not %s) and (not %s))))";

        int length = in.length;
        for (int i = 0; i < length; ++i) {
            assertFilterRewritten(valueType, encoded[i], in[i]);
            assertFilterRewritten(valueType, filterUnrelated.formatted(encoded[i]), filterUnrelated.formatted(in[i]));
            assertFilterRewritten(valueType, filterOr.formatted(encoded[i], encoded[(i + 1) % length]),
                    filterOr.formatted(in[i], in[(i + 1) % length]));
            assertFilterRewritten(valueType, filterAnd.formatted(encoded[i], encoded[(i + 1) % length]),
                    filterAnd.formatted(in[i], in[(i + 1) % length]));
            assertFilterRewritten(valueType, filterAndComplex.formatted(encoded[i], encoded[(i + 1) % length], encoded[(i + 2) % length], encoded[(i + 3) % length]),
                    filterAndComplex.formatted(in[i], in[(i + 1) % length], in[(i + 2) % length], in[(i + 3) % length]));
            assertFilterRewritten(valueType, filterNotComplex.formatted(encoded[i], encoded[(i + 1) % length], encoded[(i + 2) % length], encoded[(i + 3) % length]),
                    filterNotComplex.formatted(in[i], in[(i + 1) % length], in[(i + 2) % length], in[(i + 3) % length]));
        }
    }

    @Test
    void fastMapPredicateIsRewrittenForSupportedValues() {
        String[] in = {
                "in(fastsearchmap.decode(map.lookup), \":\")",
                "in(fastsearchmap.decode(map.lookup), \"a:\")",
                "in(fastsearchmap.decode(map.lookup), \":b\")",
                "in(fastsearchmap.decode(map.lookup), \"a:b\")",
                "in(fastsearchmap.decode(map.lookup, \"::\"), \"a::b\")",
                "in(fastsearchmap.decode(map.lookup, \"=\"), \"k=v\")",
                "in(fastsearchmap.decode(map.lookup, \" -> \"), \"key -> value\", \"foo -> bar\")"
        };
        String[] encoded = {
                "in(map$lookup, %s)".formatted(keyValuePair("", "")),
                "in(map$lookup, %s)".formatted(keyValuePair("a", "")),
                "in(map$lookup, %s)".formatted(keyValuePair("", "b")),
                "in(map$lookup, %s)".formatted(keyValuePair("a", "b")),
                "in(map$lookup, %s)".formatted(keyValuePair("a", "b")),
                "in(map$lookup, %s)".formatted(keyValuePair("k", "v")),
                "in(map$lookup, %s, %s)".formatted(keyValuePair("key", "value"), keyValuePair("foo", "bar"))
        };
        assertRewritten("string", in, encoded);

        String[] inNumerical = {
                "in(fastsearchmap.decode(map.lookup), \":42\")",
                "in(fastsearchmap.decode(map.lookup), \"-3:-42\")",
                "in(fastsearchmap.decode(map.lookup, \"::\"), \"-3::-42\")",
                "in(fastsearchmap.decode(map.lookup, \"=\"), \"=42\")",
                "in(fastsearchmap.decode(map.lookup, \" -> \"), \"5 -> 15\", \"-10 -> 100\")"
        };
        String[] encodedInt = {
                "in(map$lookup, %s)".formatted(keyValue8Pair("", 42)),
                "in(map$lookup, %s)".formatted(keyValue8Pair("-3", -42)),
                "in(map$lookup, %s)".formatted(keyValue8Pair("-3", -42)),
                "in(map$lookup, %s)".formatted(keyValue8Pair("", 42)),
                "in(map$lookup, %s, %s)".formatted(keyValue8Pair("5", 15), keyValue8Pair("-10", 100))
        };
        assertRewritten("int", inNumerical, encodedInt);

        String[] encodedLong = {
                "in(map$lookup, %s)".formatted(keyValue16Pair("", 42)),
                "in(map$lookup, %s)".formatted(keyValue16Pair("-3", -42)),
                "in(map$lookup, %s)".formatted(keyValue16Pair("-3", -42)),
                "in(map$lookup, %s)".formatted(keyValue16Pair("", 42)),
                "in(map$lookup, %s, %s)".formatted(keyValue16Pair("5", 15), keyValue16Pair("-10", 100))
        };
        assertRewritten("long", inNumerical, encodedLong);

        String[] inIntBounds = {
                "in(fastsearchmap.decode(map.lookup), \"a:2147483647\")",
                "in(fastsearchmap.decode(map.lookup), \"a:-2147483648\")",
                "in(fastsearchmap.decode(map.lookup), \"a:0\")"
        };
        String[] encodedIntBounds = {
                "in(map$lookup, %s)".formatted(keyValue8Pair("a", Integer.MAX_VALUE)),
                "in(map$lookup, %s)".formatted(keyValue8Pair("a", Integer.MIN_VALUE)),
                "in(map$lookup, %s)".formatted(keyValue8Pair("a", 0))
        };
        assertRewritten("int", inIntBounds, encodedIntBounds);

        String[] inLongBounds = {
                "in(fastsearchmap.decode(map.lookup), \"a:9223372036854775807\")",
                "in(fastsearchmap.decode(map.lookup), \"a:-9223372036854775808\")",
                "in(fastsearchmap.decode(map.lookup), \"a:2147483648\")" // Beyond int, but fine for long
        };
        String[] encodedLongBounds = {
                "in(map$lookup, %s)".formatted(keyValue16Pair("a", Long.MAX_VALUE)),
                "in(map$lookup, %s)".formatted(keyValue16Pair("a", Long.MIN_VALUE)),
                "in(map$lookup, %s)".formatted(keyValue16Pair("a", 2147483648L))
        };
        assertRewritten("long", inLongBounds, encodedLongBounds);
    }

    @Test
    void fastMapInPredicateIsNotRewrittenWhenArgumentEncodingFails() {
        String[] in = {
                "in(fastsearchmap.decode(map.lookup), \"a:b:c\")",
                "in(fastsearchmap.decode(map.lookup), \"a\\u007f:b\")",
                "in(fastsearchmap.decode(map.lookup), \"a:b:\")",
                "in(fastsearchmap.decode(map.lookup), \":b:c\")",
                "in(fastsearchmap.decode(map.lookup), \"a:b\", \"b:c:d\", \"d:e\")",
                "in(fastsearchmap.decode(map.lookup, \"\"), \"ab\")",
                "in(fastsearchmap.decode(map.lookup, \"=\"), \"k==v\")",
                "in(fastsearchmap.decode(map.lookup, \"::\"), \"a:::c\")",
                "in(fastsearchmap.decode(map.lookup, \" -> \"), \"key -> value\", \"foo -> bar -> baz\")"
        };

        for (String op : in) {
            assertFilterUnchangedByRewrite("string", op);
        }

        String[] inNumerical = {
                "in(fastsearchmap.decode(map.lookup), \"a:\")",
                "in(fastsearchmap.decode(map.lookup), \"a:000\")",
                "in(fastsearchmap.decode(map.lookup), \"a:015\")",
                "in(fastsearchmap.decode(map.lookup), \"a:--1\")",
                "in(fastsearchmap.decode(map.lookup), \"a:+1\")",
                "in(fastsearchmap.decode(map.lookup), \"a:1.0\")",
                "in(fastsearchmap.decode(map.lookup), \"a:1.\")",
                "in(fastsearchmap.decode(map.lookup), \"a:1:\")",
                "in(fastsearchmap.decode(map.lookup), \"a:1:0\")",
                "in(fastsearchmap.decode(map.lookup), \"a:-0\")", // Parses, but is not canonical
                "in(fastsearchmap.decode(map.lookup), \"a:\u0665\")", // Arabic-Indic 5, which parseInt accepts
                "in(fastsearchmap.decode(map.lookup), \"a: 1\")",
                "in(fastsearchmap.decode(map.lookup), \"a:-\")",
                "in(fastsearchmap.decode(map.lookup), \"a:9223372036854775808\")", // Overflows long
        };

        for (String op : inNumerical) {
            assertFilterUnchangedByRewrite("int", op);
            assertFilterUnchangedByRewrite("long", op);
        }

        // Overflows int, but is rewritten for long above
        assertFilterUnchangedByRewrite("int", "in(fastsearchmap.decode(map.lookup), \"a:2147483648\")");
    }

    @Test
    void fastMapInPredicateIsNotRewrittenForUnsupportedTypes() {
        String[] in = {
                "in(fastsearchmap.decode(map.lookup), \"a:42.0\")"
        };

        assertFilterUnchangedByRewrite("float", in[0]);
        assertFilterUnchangedByRewrite("double", in[0]);
    }

    @Test
    void filtersNotUsingFastSearchMapDecodeAreNotRewritten() {
        String[] filters = {
                "in(map.lookup, \"foo:bar\")",
                "in(map.key, \"abc\", \"def\")",
                "in(map.value, \"abc\", \"def\") or istrue(my_bool_attribute)",
                "range(1990, 2012, year) and range(1800, 3012, year, true, true)",
                "(regex(\"bar.*\", some_field) or regex(\"baz.*\", other_field)) and not regex(\".*foo\", some_field)"
        };

        for (String filter : filters) {
            assertFilterUnchangedByRewrite("string", filter);
        }
    }

    @Test
    void field_aliases_are_resolved_to_attribute_names() {
        for (var indexMode : ClusterConfig.IndexMode.Enum.values()) {
            String grouping = "all(group(bar) filter(regex(\"x\", baz)) each(output(max(attribute(bar)), sum(baz))))";
            Query query = createQuery(grouping);
            resolveAliases(indexMode, query);
            assertEquals(List.of("foo", "baz", "foo", "baz"), attributeNames(query), indexMode.toString());
            assertEquals(grouping, query.getSelect().getGrouping().get(0).getRootOperation().toString(),
                         "Labels are kept as written");
        }
    }

    @Test
    void resolved_field_alias_survives_copy() {
        Query query = createQuery("all(group(bar) each(output(count())))");
        resolveAliases(ClusterConfig.IndexMode.Enum.INDEX, query);
        var copy = query.getSelect().getGrouping().get(0).getRootOperation().copy(null);
        assertEquals("foo", ((AttributeValue)copy.getGroupBy()).getAttributeName());
        assertEquals("bar", copy.getGroupBy().toString());
    }

    @Test
    void field_aliases_pass_validation_and_are_resolved() {
        var attributesConfig = new AttributesConfig.Builder()
                .attribute(new AttributesConfig.Attribute.Builder().name("foo")
                                   .datatype(AttributesConfig.Attribute.Datatype.INT64))
                .build();
        var clusterConfig = clusterConfig(ClusterConfig.IndexMode.Enum.INDEX);
        Query query = createQuery("all(group(bar) each(output(count())))");
        new Execution(new Chain<Searcher>(new GroupingValidator(clusterConfig, attributesConfig),
                                          new GroupingRewriteSearcher(clusterConfig, attributesConfig)),
                      Execution.Context.createContextStub(aliasIndexFacts()))
                .search(query);
        assertEquals(List.of("foo"), attributeNames(query));
    }

    @Test
    void struct_field_aliases_pass_validation_and_are_resolved() {
        var attributesConfig = new AttributesConfig.Builder()
                .attribute(new AttributesConfig.Attribute.Builder().name("mystruct.sentiment")
                                   .datatype(AttributesConfig.Attribute.Datatype.INT32)
                                   .collectiontype(AttributesConfig.Attribute.Collectiontype.ARRAY))
                .build();
        SearchDefinition sd = new SearchDefinition("test");
        sd.addIndex(new Index("mystruct.sentiment"));
        sd.addAlias("my_sentiment", "mystruct.sentiment");
        for (var indexMode : ClusterConfig.IndexMode.Enum.values()) {
            var clusterConfig = clusterConfig(indexMode);
            String grouping = "all(group(my_sentiment) each(output(count(), max(attribute(my_sentiment)))))";
            Query query = createQuery(grouping);
            new Execution(new Chain<Searcher>(new GroupingValidator(clusterConfig, attributesConfig),
                                              new GroupingRewriteSearcher(clusterConfig, attributesConfig)),
                          Execution.Context.createContextStub(new IndexFacts(new IndexModel(sd))))
                    .search(query);
            assertEquals(List.of("mystruct.sentiment", "mystruct.sentiment"), attributeNames(query), indexMode.toString());
            assertEquals(grouping, query.getSelect().getGrouping().get(0).getRootOperation().toString(),
                         "Labels are kept as written");
        }
    }

    private static IndexFacts aliasIndexFacts() {
        SearchDefinition sd = new SearchDefinition("test");
        sd.addIndex(new Index("foo"));
        sd.addIndex(new Index("baz"));
        sd.addAlias("bar", "foo");
        return new IndexFacts(new IndexModel(sd));
    }

    private static void resolveAliases(ClusterConfig.IndexMode.Enum indexMode, Query query) {
        new Execution(new GroupingRewriteSearcher(clusterConfig(indexMode), new AttributesConfig.Builder().build()),
                      Execution.Context.createContextStub(aliasIndexFacts()))
                .search(query);
    }

    private static List<String> attributeNames(Query query) {
        List<String> names = new ArrayList<>();
        query.getSelect().getGrouping().get(0).getRootOperation().visitExpressions(exp -> {
            if (exp instanceof AttributeValue value) names.add(value.getAttributeName());
            else if (exp instanceof AttributeFunction function) names.add(function.getAttributeName());
        });
        return names;
    }

    private static AttributesConfig createFastMapLookupConfig() {
        var builder = new AttributesConfig.Builder();
        builder.attribute(new AttributesConfig.Attribute.Builder().name("map$lookup")
                                  .datatype(AttributesConfig.Attribute.Datatype.STRING)
                                  .collectiontype(AttributesConfig.Attribute.Collectiontype.ARRAY));
        return new AttributesConfig(builder);
    }

    private static Schema schemaWithLookup(String name, String valueType) {
        return new Schema.Builder(name)
                .add(new Field.Builder("map", "map<string," + valueType + ">").addFastMapSearch("lookup").build())
                .build();
    }

    private static SchemaInfo schemaInfo(Schema ... schemas) {
        var cluster = new Cluster.Builder("myCluster");
        for (var schema : schemas)
            cluster.addSchema(schema.name());
        return new SchemaInfo(List.of(schemas), List.of(cluster.build()));
    }

    private static Query restricted(Query query, String ... schemas) {
        query.getModel().setRestrict(String.join(",", schemas));
        return query;
    }

    private static Field.Type resolvedValueType(SchemaInfo schemaInfo, Query query) {
        rewriteGrouping(ClusterConfig.IndexMode.Enum.INDEX, createFastMapLookupConfig(), schemaInfo, query);
        return valueTypeOf(query);
    }

    private static Field.Type valueTypeOf(Query query) {
        var function = (FastSearchMapDecodeFunction)query.getSelect().getGrouping().get(0).getRootOperation().getGroupBy();
        return function.getValueType().orElseThrow();
    }

    private static void assertFastMapLookupRejected(String expectedMessage, SchemaInfo schemaInfo, Query query) {
        var exception = assertThrows(IllegalArgumentException.class,
                                     () -> rewriteGrouping(ClusterConfig.IndexMode.Enum.INDEX,
                                                           createFastMapLookupConfig(), schemaInfo, query));
        assertEquals(expectedMessage, exception.getMessage());
    }

    private static Query createQuery(String groupingExpression) {
        Query query = new Query();
        GroupingRequest req = GroupingRequest.newInstance(query);
        req.setRootOperation(GroupingOperation.fromString(groupingExpression));
        return query;
    }

    private static ClusterConfig clusterConfig(ClusterConfig.IndexMode.Enum indexMode) {
        return new ClusterConfig.Builder().clusterName("myCluster").indexMode(indexMode).build();
    }

    /** Runs GroupingValidator followed by this searcher, in the order they have in the search chain. */
    private static void runWithValidator(ClusterConfig.IndexMode.Enum indexMode, SchemaInfo schemaInfo, Query query) {
        var attributesConfig = createFastMapLookupConfig();
        new Execution(new Chain<Searcher>(new GroupingValidator(clusterConfig(indexMode), attributesConfig),
                                          new GroupingRewriteSearcher(clusterConfig(indexMode), attributesConfig)),
                      Execution.Context.createContextStub(schemaInfo))
                .search(query);
    }

    private static void rewriteGrouping(ClusterConfig.IndexMode.Enum indexMode, AttributesConfig attributesConfig,
                                        SchemaInfo schemaInfo, Query query) {
        new Execution(new GroupingRewriteSearcher(clusterConfig(indexMode), attributesConfig),
                      Execution.Context.createContextStub(schemaInfo))
                .search(query);
    }

}
