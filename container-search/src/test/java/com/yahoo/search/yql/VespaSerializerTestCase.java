// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.yql;

import com.yahoo.language.Language;
import com.yahoo.prelude.Index;
import com.yahoo.prelude.IndexFacts;
import com.yahoo.prelude.IndexModel;
import com.yahoo.prelude.SearchDefinition;
import com.yahoo.prelude.query.IntItem;
import com.yahoo.prelude.query.Limit;
import com.yahoo.prelude.query.RangeItem;
import com.yahoo.prelude.query.SameElementItem;
import com.yahoo.search.Query;
import com.yahoo.search.grouping.Continuation;
import com.yahoo.search.grouping.GroupingRequest;
import com.yahoo.search.grouping.request.AllOperation;
import com.yahoo.search.grouping.request.AttributeFunction;
import com.yahoo.search.grouping.request.CountAggregator;
import com.yahoo.search.grouping.request.EachOperation;
import com.yahoo.search.grouping.request.GroupingOperation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.yahoo.prelude.query.AndSegmentItem;
import com.yahoo.prelude.query.Item;
import com.yahoo.prelude.query.MapMatchItem;
import com.yahoo.prelude.query.MarkerWordItem;
import com.yahoo.prelude.query.NotItem;
import com.yahoo.prelude.query.PhraseSegmentItem;
import com.yahoo.prelude.query.WordItem;
import com.yahoo.search.query.QueryTree;
import com.yahoo.search.query.parser.Parsable;
import com.yahoo.search.query.parser.ParserEnvironment;


import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class VespaSerializerTestCase {

    private static final String SELECT = "select ignoredfield from sourceA where ";
    private YqlParser parser;

    @BeforeEach
    public void setUp() throws Exception {
        ParserEnvironment env = new ParserEnvironment();
        parser = new YqlParser(env);
    }

    @AfterEach
    public void tearDown() throws Exception {
        parser = null;
    }

    static private IndexFacts createIndexFactsForInTest() {
        SearchDefinition sd = new SearchDefinition("sourceA");
        Index fieldIndex = new Index("field");
        fieldIndex.setInteger(true);
        sd.addIndex(fieldIndex);
        Index stringIndex = new Index("string");
        stringIndex.setString(true);
        sd.addIndex(stringIndex);
        return new IndexFacts(new IndexModel(sd));
    }

    @Test
    void requireThatGroupingRequestsAreSerialized() {
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(new WordItem("foo"));
        assertEquals("default contains ({implicitTransforms: false}\"foo\")",
                VespaSerializer.serialize(query));

        newGroupingRequest(query, new AllOperation().setGroupBy(new AttributeFunction("a"))
                .addChild(new EachOperation().addOutput(new CountAggregator())));
        assertEquals("default contains ({implicitTransforms: false}\"foo\") " +
                "| all(group(attribute(a)) each(output(count())))",
                VespaSerializer.serialize(query));

        newGroupingRequest(query, new AllOperation().setGroupBy(new AttributeFunction("b"))
                .addChild(new EachOperation().addOutput(new CountAggregator())));
        assertEquals("default contains ({implicitTransforms: false}\"foo\") " +
                "| all(group(attribute(a)) each(output(count()))) " +
                "| all(group(attribute(b)) each(output(count())))",
                VespaSerializer.serialize(query));
    }

    @Test
    void requireThatGroupingContinuationsAreSerialized() {
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(new WordItem("foo"));
        assertEquals("default contains ({implicitTransforms: false}\"foo\")",
                VespaSerializer.serialize(query));

        newGroupingRequest(query, new AllOperation().setGroupBy(new AttributeFunction("a"))
                        .addChild(new EachOperation().addOutput(new CountAggregator())),
                Continuation.fromString("BCBCBCBEBG"),
                Continuation.fromString("BCBKCBACBKCCK"));
        assertEquals("default contains ({implicitTransforms: false}\"foo\") " +
                "| { continuations:['BCBCBCBEBG', 'BCBKCBACBKCCK'] }" +
                "all(group(attribute(a)) each(output(count())))",
                VespaSerializer.serialize(query));

        newGroupingRequest(query, new AllOperation().setGroupBy(new AttributeFunction("b"))
                        .addChild(new EachOperation().addOutput(new CountAggregator())),
                Continuation.fromString("BCBBBBBDBF"),
                Continuation.fromString("BCBJBPCBJCCJ"));
        assertEquals("default contains ({implicitTransforms: false}\"foo\") " +
                "| { continuations:['BCBCBCBEBG', 'BCBKCBACBKCCK'] }" +
                "all(group(attribute(a)) each(output(count()))) " +
                "| { continuations:['BCBBBBBDBF', 'BCBJBPCBJCCJ'] }" +
                "all(group(attribute(b)) each(output(count())))",
                VespaSerializer.serialize(query));
    }

    @Test
    void testAnd() {
        parseAndConfirm("(description contains \"a\" AND title contains \"that\")");
    }

    private void parseAndConfirm(String expected) {
        parseAndConfirm(expected, expected);
    }

    private void parseAndConfirm(String expected, String toParse) {
        QueryTree item = parser.parse(new Parsable().setQuery(SELECT + toParse + ";"));
        String q = VespaSerializer.serialize(item.getRoot());
        assertEquals(expected, q);
    }

    @Test
    void testLabelWrapper() {
        parseAndConfirm("labeled(description contains \"a\", \"mylabel\", 2.5)");
        parseAndConfirm("labeled((description contains \"a\" OR title contains \"b\"), \"my \\\"quoted\\\" label\", 1.0)");
    }

    @Test
    void testAndNot() {
        parseAndConfirm("(description contains \"a\") AND !(title contains \"that\")");
    }

    @Test
    void testEquiv() {
        parseAndConfirm("title contains equiv(\"a\", \"b\")");
    }

    @Test
    void testGeoLocation() {
        parseAndConfirm("geoLocation(workplace, 63.418417, 10.433033, \"0.5 deg\")");
        parseAndConfirm("geoLocation(headquarters, 37.41638, -122.024683, \"180.0 deg\")");
        parseAndConfirm("geoLocation(home, -17.0, 42.0, \"0.0 deg\")");
        parseAndConfirm("geoLocation(workplace, -12.0, -34.0, \"-1.0 deg\")");
        parseAndConfirm("({label: \"x\"}geoLocation(workplace, 63.418417, 10.433033, \"0.5 deg\"))");
        parseAndConfirm("(({label: \"x\"}geoLocation(pos, 63.4, 10.4, \"0.5 deg\")) AND foo contains \"bar\")");
    }

    @Test
    void testGeoBoundingBox() {
        parseAndConfirm("geoBoundingBox(workplace, -63.418417, -10.433033, 63.5, 10.5)");
        parseAndConfirm("({label: \"x\"}geoBoundingBox(workplace, -63.418417, -10.433033, 63.5, 10.5))");
        parseAndConfirm("(({label: \"x\"}geoBoundingBox(pos, -63.418417, -10.433033, 63.5, 10.5)) AND foo contains \"bar\")");
    }

    @Test
    void testNear() {
        parseAndConfirm("title contains near(\"a\", \"b\")");
        parseAndConfirm("title contains ({distance: 50}near(\"a\", \"b\"))");
    }

    @Test
    void testPhraseInNear() {
        parseAndConfirm("default contains ({distance: 18}near(\"sales\", phrase(\"m\\u16C1\", \"ampersandsign\\u16C1\", \"a\")))",
                        "default contains ({distance: 18}near('sales',phrase('mᛁ','ampersandsignᛁ','a')))");
    }

    @Test
    void testEquivInNear() {
        parseAndConfirm("default contains ({distance: 5}near(\"A\", equiv(\"B\", \"C\")))",
                        "default CONTAINS ({distance:5,exclusionDistance:5}near('A', !equiv('B', 'C')))");
    }

    @Test
    void testSparseTensorDotProduct() {
        parseAndConfirm("sparseTensorDotProduct(sparse_embedding, {\"a\": 1.5, \"b\": -0.25, \"c\": 3.0})");
        parseAndConfirm("{label: \"foo\"}sparseTensorDotProduct(sparse_embedding, {\"a\": 1.0E-5, \"b\": 1.0E20})");
        parseAndConfirm("sparseTensorDotProduct(sparse_embedding, {\"a\": 2.0})",
                        "sparseTensorDotProduct(sparse_embedding, {\"a\": 2})");
        parseAndConfirm("sparseTensorDotProduct(sparse_embedding, {\"with\\\"quote\": 2.0})");
    }

    @Test
    void testSparseTensorWand() {
        parseAndConfirm("sparseTensorWand(sparse_embedding, my_property)");
        parseAndConfirm("{targetHits: 42}sparseTensorWand(sparse_embedding, my_property)");
        parseAndConfirm("{totalTargetHits: 1000}sparseTensorWand(sparse_embedding, my_property)");
        parseAndConfirm("{label: \"foo\", targetHits: 10, scoreThreshold: 2.5}sparseTensorWand(sparse_embedding, my_property)");
    }

    @Test
    void testSparseTensorWandScoreThresholdInScientificNotation() {
        // Double.toString uses scientific notation for very small and very large values
        parseAndConfirm("{scoreThreshold: 1.0E-5}sparseTensorWand(sparse_embedding, my_property)");
        parseAndConfirm("{scoreThreshold: 1.0E20}sparseTensorWand(sparse_embedding, my_property)");
        parseAndConfirm("{scoreThreshold: -2.5E-7}sparseTensorWand(sparse_embedding, my_property)");
    }

    @Test
    void testNearestNeighbor() {
        parseAndConfirm("{label: \"foo\", targetHits: 1000}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 42}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 1, hnsw.exploreAdditionalHits: 76}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 2, approximate: false}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 3, hnsw.exploreAdditionalHits: 67, approximate: false}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 4, distanceThreshold: 100100.25}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 5, quantizeQuery: true}nearestNeighbor(semantic_embedding, my_property)");
    }

    @Test
    void testNearestNeighborWithHnswTuningParameters() {
        parseAndConfirm("{targetHits: 10, hnsw.approximateThreshold: 0.05}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 10, hnsw.explorationSlack: 0.1}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 10, hnsw.filterFirstExploration: 0.3}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 10, hnsw.filterFirstThreshold: 0.2}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 10, hnsw.postFilterThreshold: 0.8}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 10, hnsw.targetHitsMaxAdjustmentFactor: 20.0}nearestNeighbor(semantic_embedding, my_property)");
        parseAndConfirm("{targetHits: 10, hnsw.filterFirstExploration: 0.25, hnsw.filterFirstThreshold: 0.1, hnsw.postFilterThreshold: 0.9}nearestNeighbor(semantic_embedding, my_property)");
    }

    @Test
    void testTrueAndFalse() {
        parseAndConfirm("true");
        parseAndConfirm("false");
    }

    @Test
    void testNumbers() {
        parseAndConfirm("title = 500");
        parseAndConfirm("title > 500");
        parseAndConfirm("title < 500");
    }

    @Test
    void testBoolean() {
        parseAndConfirm("flag = true");
        parseAndConfirm("flag = false");
    }

    @Test
    void testAnnotatedNumbers() {
        parseAndConfirm("title = ({filter: true}500)");
        parseAndConfirm("title > ({filter: true}500)");
        parseAndConfirm("title < ({filter: true}(-500))");
        parseAndConfirm("title <= ({filter: true}(-500))", "([{filter: true}](-500)) >= title");
        parseAndConfirm("title <= ({filter: true}(-500))");
    }

    @Test
    void testRange() {
        parseAndConfirm("range(title, 1, 500)");
    }

    @Test
    void testAnnotatedRange() {
        parseAndConfirm("{filter: true}range(title, 1, 500)");
    }

    @Test
    void testStringRange() {
        parser = new YqlParser(new ParserEnvironment().setIndexFacts(createIndexFactsForInTest()));
        parseAndConfirm("range(string, \"aaa\", \"zzz\")");
        parseAndConfirm("{bounds: \"leftOpen\"}range(string, \"aaa\", \"zzz\")");
        parseAndConfirm("{bounds: \"rightOpen\"}range(string, \"aaa\", \"zzz\")");
        parseAndConfirm("{bounds: \"open\"}range(string, \"aaa\", \"zzz\")");
        parseAndConfirm("{filter: true, bounds: \"open\"}range(string, \"aaa\", \"zzz\")");
        parseAndConfirm("{filter: true}range(string, \"aaa\", \"zzz\")");
        parseAndConfirm("{bounds: \"open\"}range(string, -Infinity, Infinity)");
        parseAndConfirm("{bounds: \"open\"}range(string, -Infinity, Infinity)");
    }

    @Test
    void testOrderedNear() {
        parseAndConfirm("title contains onear(\"a\", \"b\")");
    }

    @Test
    void testOr() {
        parseAndConfirm("(description contains \"a\" OR title contains \"that\")");
    }

    @Test
    void testDotProduct() {
        parseAndConfirm("dotProduct(description, {\"a\": 1, \"b\": 2})");
    }

    @Test
    void testPredicate() {
        parseAndConfirm("predicate(boolean,{\"gender\":\"male\"},{\"age\":25L})");
        parseAndConfirm("predicate(boolean,{\"gender\":\"male\",\"hobby\":\"music\",\"hobby\":\"hiking\"}," +
                "{\"age\":25L})",
                "predicate(boolean,{\"gender\":\"male\",\"hobby\":[\"music\",\"hiking\"]},{\"age\":25})");
        parseAndConfirm("predicate(boolean,{\"0x3\":{\"gender\":\"male\"},\"0x1\":{\"hobby\":\"music\"},\"0x1\":{\"hobby\":\"hiking\"}},{\"0x80ffffffffffffff\":{\"age\":23L}})",
                "predicate(boolean,{\"0x3\":{\"gender\":\"male\"},\"0x1\":{\"hobby\":[\"music\",\"hiking\"]}},{\"0x80ffffffffffffff\":{\"age\":23L}})");
        parseAndConfirm("predicate(boolean,0,0)");
        parseAndConfirm("predicate(boolean,0,0)", "predicate(boolean,null,void)");
        parseAndConfirm("predicate(boolean,0,0)", "predicate(boolean,{},{})");
        parseAndConfirm("({label: \"l\"}predicate(boolean,{\"gender\":\"male\"},{\"age\":25L}))");
        parseAndConfirm("({ranked: false, weight: 50}predicate(boolean,0,0))");
    }

    @Test
    void testPhrase() {
        parseAndConfirm("description contains phrase(\"a\", \"b\")");
    }

    @Test
    void testAnnotatedPhrase() {
        parseAndConfirm("description contains ({id: 1}phrase(\"a\", \"b\"))");
    }

    @Test
    void testAnnotatedNear() {
        parseAndConfirm("description contains ({distance: 37}near(\"a\", \"b\"))");
    }

    @Test
    void testAnnotatedOnear() {
        parseAndConfirm("description contains ({distance: 37}onear(\"a\", \"b\"))");
    }

    @Test
    void testAnnotatedEquiv() {
        parseAndConfirm("description contains ({id: 1}equiv(\"a\", \"b\"))");
    }

    @Test
    void testAnnotatedPhraseSegment() {
        PhraseSegmentItem phraseSegment = new PhraseSegmentItem("abc", true, false);
        phraseSegment.addItem(new WordItem("a", "indexNamePlaceholder"));
        phraseSegment.addItem(new WordItem("b", "indexNamePlaceholder"));
        phraseSegment.setIndexName("someIndexName");
        phraseSegment.setLabel("labeled");
        phraseSegment.lock();
        String q = VespaSerializer.serialize(phraseSegment);
        assertEquals("someIndexName contains ({origin: {original: \"abc\", offset: 0, length: 3}, label: \"labeled\"}phrase(\"a\", \"b\"))", q);
    }

    @Test
    void testSameElementWithRange() {
        SameElementItem sameElement = new SameElementItem("myMap");
        sameElement.addItem(new IntItem(209, "key"));
        sameElement.addItem(new RangeItem(10, 20, "value"));
        assertEquals("myMap contains sameElement(key = 209, range(value, 10, 20))",
                     VespaSerializer.serialize(sameElement));
    }

    @Test
    void testSameElement() {
        SameElementItem sameElement = new SameElementItem("ss");
        sameElement.addItem(new WordItem("a", "f1"));
        sameElement.addItem(new WordItem("b", "f2"));
        assertEquals("ss:{f1:a f2:b}", sameElement.toString());
        assertEquals("ss contains sameElement(f1 contains ({implicitTransforms: false}\"a\"), f2 contains ({implicitTransforms: false}\"b\"))", VespaSerializer.serialize(sameElement));
    }

    @Test
    void testSameElementWithElementFilter() {
        SameElementItem sameElement = new SameElementItem("bools");
        sameElement.setElementFilter(List.of(1, 2, 5));
        sameElement.addItem(new WordItem("true", ""));
        assertEquals("bools contains ({elementFilter: [1, 2, 5]} sameElement(({implicitTransforms: false}\"true\")))",
                     VespaSerializer.serialize(sameElement));

        SameElementItem single = new SameElementItem("bools");
        single.setElementFilter(List.of(42));
        single.addItem(new WordItem("true", ""));
        assertEquals("bools contains ({elementFilter: [42]} sameElement(({implicitTransforms: false}\"true\")))",
                     VespaSerializer.serialize(single));
    }

    @Test
    void testSameElementWithLabel() {
        SameElementItem sameElement = new SameElementItem("persons");
        sameElement.setLabel("se");
        sameElement.addItem(new WordItem("john", "name"));
        assertEquals("persons contains ({label: \"se\"} sameElement(name contains ({implicitTransforms: false}\"john\")))",
                     VespaSerializer.serialize(sameElement));

        sameElement.setElementFilter(List.of(2, 1));
        assertEquals("persons contains ({elementFilter: [1, 2], label: \"se\"} sameElement(name contains ({implicitTransforms: false}\"john\")))",
                     VespaSerializer.serialize(sameElement));

        parseAndConfirm("persons contains ({label: \"se\"} sameElement(name contains \"john\"))");
        parseAndConfirm("persons contains ({elementFilter: [1, 2], label: \"se\"} sameElement(name contains \"john\"))");
        parseAndConfirm("persons contains ({label: \"se\"} sameElement(name contains \"john\", year = 1990))");
        // The labels of the sameElement and of its children are kept apart
        parseAndConfirm("persons contains ({label: \"se\"} sameElement(name contains ({label: \"n\"}\"john\")))");
        // Unlabeled, there are no annotations and no parentheses
        parseAndConfirm("persons contains sameElement(name contains \"john\")");

        SameElementItem escaped = new SameElementItem("persons");
        escaped.setLabel("a\"b");
        escaped.addItem(new WordItem("john", "name"));
        assertEquals("persons contains ({label: \"a\\\"b\"} sameElement(name contains ({implicitTransforms: false}\"john\")))",
                     VespaSerializer.serialize(escaped));
    }

    @Test
    void testSameElementWithNumericChild() {
        // The ints[1] = 2 sugar produces an IntItem child with empty index, which must serialize as a bare number
        parseAndConfirm("ints contains ({elementFilter: [1]} sameElement(2))", "ints[1] = 2");
        parseAndConfirm("doubles contains ({elementFilter: [0]} sameElement(1.5))", "doubles[0] = 1.5");
        parseAndConfirm("bools contains ({elementFilter: [0]} sameElement(\"true\"))", "bools[0] = true");

        // The serialized forms are stable: they parse back to themselves
        parseAndConfirm("ints contains ({elementFilter: [1]} sameElement(2))");
        parseAndConfirm("doubles contains ({elementFilter: [0]} sameElement(1.5))");

        // Map sugar children keep their key/value indexes
        parseAndConfirm("my_map contains mapMatch(key contains \"foo\", value = 10)", "my_map{\"foo\"} = 10");
    }

    @Test
    void testMapMatch() {
        // The map access sugar serializes as mapMatch
        parseAndConfirm("my_map contains mapMatch(key contains \"foo\", value contains \"bar\")", "my_map{\"foo\"} contains \"bar\"");
        parseAndConfirm("my_map contains mapMatch(key contains \"foo\", value = 10)", "my_map{\"foo\"} = 10");
        parseAndConfirm("my_map contains mapMatch(key = 7, value contains \"bar\")", "my_map{7} contains \"bar\"");
        parseAndConfirm("my_map contains mapMatch(key contains \"foo\", range(value, 5, 10))", "range(my_map{\"foo\"}, 5, 10)");
        parseAndConfirm("my_map.lookup contains mapMatch(key contains \"foo\", value = 10)", "my_map.lookup{\"foo\"} = 10");

        // The serialized form parses back to itself, as a MapMatchItem
        parseAndConfirm("my_map contains mapMatch(key contains \"foo\", value contains \"bar\")");
        parseAndConfirm("my_map contains mapMatch(key contains \"foo\", value = 10)");
        parseAndConfirm("my_map contains mapMatch(key contains \"foo\", range(value, 5, 10))");
        parseAndConfirm("my_map contains mapMatch(key contains \"foo\", value contains ({prefix: true}\"ba\"))");
        QueryTree tree = parser.parse(new Parsable().setQuery(SELECT + "my_map contains mapMatch(key contains \"foo\", value = 10);"));
        assertEquals(MapMatchItem.class, tree.getRoot().getClass());
    }

    @Test
    void testSameElementWithNumericRangeChild() {
        // A non-equality IntItem child with an empty index must also serialize as a bare
        // range/comparison, not with a "default" field prefix (same bug as equality, for the
        // open-bound and two-sided-range branches of NumberSerializer).
        SameElementItem lowerBound = new SameElementItem("ints");
        lowerBound.setElementFilter(List.of(1));
        lowerBound.addItem(new IntItem(new com.yahoo.prelude.query.Limit(2, true), com.yahoo.prelude.query.Limit.POSITIVE_INFINITY, ""));
        assertEquals("ints contains ({elementFilter: [1]} sameElement(_ >= 2))",
                     VespaSerializer.serialize(lowerBound));

        SameElementItem upperBound = new SameElementItem("ints");
        upperBound.setElementFilter(List.of(1));
        upperBound.addItem(new IntItem(com.yahoo.prelude.query.Limit.NEGATIVE_INFINITY, new com.yahoo.prelude.query.Limit(5, true), ""));
        assertEquals("ints contains ({elementFilter: [1]} sameElement(_ <= 5))",
                     VespaSerializer.serialize(upperBound));

        SameElementItem range = new SameElementItem("ints");
        range.setElementFilter(List.of(1));
        range.addItem(new IntItem(new com.yahoo.prelude.query.Limit(2, true), new com.yahoo.prelude.query.Limit(5, true), ""));
        assertEquals("ints contains ({elementFilter: [1]} sameElement(range(_, 2, 5)))",
                     VespaSerializer.serialize(range));

        // The serialized forms are stable: they parse back to themselves
        parseAndConfirm("ints contains ({elementFilter: [1]} sameElement(_ >= 2))");
        parseAndConfirm("ints contains ({elementFilter: [1]} sameElement(_ <= 5))");
        parseAndConfirm("ints contains ({elementFilter: [1]} sameElement(range(_, 2, 5)))");
        parseAndConfirm("ints contains ({elementFilter: [1]} sameElement(({bounds: \"leftOpen\"}range(_, 2, 5))))");
    }

    @Test
    void testSameElementValuePlaceholder() {
        parser = new YqlParser(new ParserEnvironment().setIndexFacts(createIndexFactsForInTest()));

        // Every syntax which requires a field name uses the "_" placeholder for the value of the element itself
        parseAndConfirm("field contains sameElement(_ >= 2)");
        parseAndConfirm("field contains sameElement(range(_, 2, 5))");
        parseAndConfirm("field contains sameElement(_ = true)");
        parseAndConfirm("string contains sameElement(range(_, \"a\", \"b\"))");
        parseAndConfirm("string contains sameElement(_ matches \"f.*\")");
        parseAndConfirm("field contains sameElement(_ in (1, 2))");
        parseAndConfirm("string contains sameElement(_ in (\"a\", \"b\"))");

        // Syntaxes which are valid without a field name keep serializing without one
        parseAndConfirm("field contains sameElement(2)", "field contains sameElement(_ = 2)");
        parseAndConfirm("string contains sameElement(\"foo\")", "string contains sameElement(_ contains \"foo\")");
    }

    @Test
    void testSameElementWithOrChild() {
        // A single AND or OR child supplies the parenthesis of the sameElement itself
        parseAndConfirm("f contains sameElement(a contains \"x\" OR b contains \"y\")");
        parseAndConfirm("f contains sameElement(a contains \"x\" AND b contains \"y\")");

        // With more than one child, every child must be serialized, also when the first is an AND or OR
        parseAndConfirm("f contains sameElement((a contains \"x\" OR b contains \"y\"), c contains \"z\")");
        parseAndConfirm("f contains sameElement((a contains \"x\" AND b contains \"y\"), c contains \"z\")");
    }

    @Test
    void testSameElementWithUriChild() {
        // A uri() child inside sameElement keeps the name of the subfield it applies to
        parseAndConfirm("f contains sameElement(url contains uri(\"http://foo.com\"))");
        parseAndConfirm("f contains sameElement(url contains uri(\"http://foo.com\"), name contains \"x\")");

        // A uri() on the element value itself has no subfield name to write
        parseAndConfirm("f contains sameElement(uri(\"http://foo.com\"))");
    }

    @Test
    void testRangeAnnotations() {
        // A leaf annotation without a bounds annotation must not leave a trailing comma in the annotation block
        IntItem closed = new IntItem(new Limit(2, true), new Limit(5, true), "field");
        closed.setLabel("foo");
        assertEquals("({label: \"foo\"}range(field, 2, 5))", VespaSerializer.serialize(closed));

        // That form parses back to an inclusive RangeItem, which has its own (also stable) canonical form
        parseAndConfirm("{label: \"foo\"}range(field, 2, 5)", "({label: \"foo\"}range(field, 2, 5))");
        parseAndConfirm("{label: \"foo\"}range(field, 2, 5)");

        // A bounds annotation alone, and both annotations together, separated by a comma
        IntItem leftOpen = new IntItem(new Limit(2, false), new Limit(5, true), "field");
        assertEquals("({bounds: \"leftOpen\"}range(field, 2, 5))", VespaSerializer.serialize(leftOpen));

        IntItem both = new IntItem(new Limit(2, false), new Limit(5, true), "field");
        both.setLabel("foo");
        assertEquals("({label: \"foo\", bounds: \"leftOpen\"}range(field, 2, 5))", VespaSerializer.serialize(both));
        parseAndConfirm("({label: \"foo\", bounds: \"leftOpen\"}range(field, 2, 5))");
    }

    @Test
    void testAnnotatedAndSegment() {
        AndSegmentItem andSegment = new AndSegmentItem("abc", true, false);
        andSegment.addItem(new WordItem("a", "indexNamePlaceholder"));
        andSegment.addItem(new WordItem("b", "indexNamePlaceholder"));
        andSegment.setLabel("labeled");
        String q = VespaSerializer.serialize(andSegment);
        assertEquals("indexNamePlaceholder contains ({origin: {original: \"abc\", offset: 0, length: 3}, andSegmenting: true}phrase(\"a\", \"b\"))", q);

        andSegment.setIndexName("someIndexName");
        andSegment.lock();
        q = VespaSerializer.serialize(andSegment);
        assertEquals("someIndexName contains ({origin: {original: \"abc\", offset: 0, length: 3}, andSegmenting: true}phrase(\"a\", \"b\"))", q);
    }

    @Test
    void testPhraseWithAnnotations() {
        parseAndConfirm("description contains phrase(({id: 15}\"a\"), \"b\")");
    }

    @Test
    void testPhraseSegmentInPhrase() {
        parseAndConfirm("description contains phrase(\"a\", \"b\", ({origin: {original: \"c d\", offset: 0, length: 3}}phrase(\"c\", \"d\")))");
    }

    @Test
    void testRank() {
        parseAndConfirm("rank(a contains \"A\", b contains \"B\")");
    }

    @Test
    void testWand() {
        parseAndConfirm("wand(description, {\"a\": 1, \"b\": 2})");
    }

    @Test
    void testWeakAnd() {
        parseAndConfirm("weakAnd(a contains \"A\", b contains \"B\")");
    }

    @Test
    void testAnnotatedWeakAnd() {
        parseAndConfirm("({" + YqlParser.TARGET_HITS + ": 10}weakAnd(a contains \"A\", b contains \"B\"))");
    }

    @Test
    void testWeightedSet() {
        parseAndConfirm("weightedSet(description, {\"a\": 1, \"b\": 2})");
    }

    @Test
    void testAnnotatedWord() {
        parseAndConfirm("description contains ({andSegmenting: true}\"a\")");
        parseAndConfirm("description contains ({weight: 37}\"a\")");
        parseAndConfirm("description contains ({id: 37}\"a\")");
        parseAndConfirm("description contains ({filter: true}\"a\")");
        parseAndConfirm("description contains ({ranked: false}\"a\")");
        parseAndConfirm("description contains ({significance: 37.0}\"a\")");
        parseAndConfirm("description contains ({implicitTransforms: false}\"a\")");
        parseAndConfirm("(description contains ({connectivity: {id: 2, weight: 0.42}, id: 1}\"a\") AND description contains ({id: 2}\"b\"))");
    }

    @Test
    void testPrefix() {
        parseAndConfirm("description contains ({prefix: true}\"a\")");
    }

    @Test
    void testSuffix() {
        parseAndConfirm("description contains ({suffix: true}\"a\")");
    }

    @Test
    void testSubstring() {
        parseAndConfirm("description contains ({substring: true}\"a\")");
    }

    @Test
    void testExoticItemTypes() {
        Item item = MarkerWordItem.createEndOfHost();
        String q = VespaSerializer.serialize(item);
        assertEquals("default contains ({implicitTransforms: false}\"$\")", q);
    }

    @Test
    void testEmptyIndex() {
        Item item = new WordItem("nalle", true);
        String q = VespaSerializer.serialize(item);
        assertEquals("default contains \"nalle\"", q);
    }


    @Test
    void testLongAndNot() {
        NotItem item = new NotItem();
        item.addItem(new WordItem("a"));
        item.addItem(new WordItem("b"));
        item.addItem(new WordItem("c"));
        item.addItem(new WordItem("d"));
        String q = VespaSerializer.serialize(item);
        assertEquals("(default contains ({implicitTransforms: false}\"a\")) AND !(default contains ({implicitTransforms: false}\"b\") OR default contains ({implicitTransforms: false}\"c\") OR default contains ({implicitTransforms: false}\"d\"))", q);
    }

    @Test
    void testPhraseAsOperatorArgument() {
        // flattening phrases is a feature, not a bug
        parseAndConfirm("description contains phrase(\"a\", \"b\", \"c\")",
                "description contains phrase(\"a\", phrase(\"b\", \"c\"))");
        parseAndConfirm("description contains equiv(\"a\", phrase(\"b\", \"c\"))");
    }

    private static void newGroupingRequest(Query query, GroupingOperation grouping, Continuation... continuations) {
        GroupingRequest request = GroupingRequest.newInstance(query);
        request.setRootOperation(grouping);
        request.continuations().addAll(List.of(continuations));
    }

    @Test
    void testNumberTypeInt() {
        parseAndConfirm("title = 500");
        parseAndConfirm("title > 500");
        parseAndConfirm("title < (-500)");
        parseAndConfirm("title >= (-500)");
        parseAndConfirm("title <= (-500)");
        parseAndConfirm("range(title, 0, 500)");
    }

    @Test
    void testNumberTypeLong() {
        parseAndConfirm("title = 549755813888L");
        parseAndConfirm("title > 549755813888L");
        parseAndConfirm("title < (-549755813888L)");
        parseAndConfirm("title >= (-549755813888L)");
        parseAndConfirm("title <= (-549755813888L)");
        parseAndConfirm("range(title, -549755813888L, 549755813888L)");
    }

    @Test
    void testNumberTypeFloat() {
        parseAndConfirm("title = 500.0"); // silly
        parseAndConfirm("title > 500.0");
        parseAndConfirm("title < (-500.0)");
        parseAndConfirm("title >= (-500.0)");
        parseAndConfirm("title <= (-500.0)");
        parseAndConfirm("range(title, 0.0, 500.0)");
    }

    @Test
    void testAnnotatedLong() {
        parseAndConfirm("title >= ({id: 2014}(-549755813888L))");
    }

    @Test
    void testHitLimit() {
        parseAndConfirm("title <= ({hitLimit: 89}(-500))");
        parseAndConfirm("title <= ({hitLimit: 89}(-500))");
        parseAndConfirm("{hitLimit: 89}range(title, 1, 500)");
    }

    @Test
    void testOpenIntervals() {
        parseAndConfirm("range(title, 0.0, 500.0)");
        parseAndConfirm("({bounds: \"open\"}range(title, 0.0, 500.0))");
        parseAndConfirm("({bounds: \"leftOpen\"}range(title, 0.0, 500.0))");
        parseAndConfirm("({bounds: \"rightOpen\"}range(title, 0.0, 500.0))");
        parseAndConfirm("({id: 500, bounds: \"rightOpen\"}range(title, 0.0, 500.0))");
    }

    @Test
    void testRegExp() {
        parseAndConfirm("foo matches \"a b\"");
    }

    @Test
    void testWordAlternatives() {
        parseAndConfirm("foo contains" + " ({origin: {original: \" trees \", offset: 1, length: 5}}"
                + "alternatives({\"trees\": 1.0, \"tree\": 0.7}))");
    }

    @Test
    void testWordAlternativesInPhrase() {
        parseAndConfirm("foo contains phrase(\"forest\","
                + " ({origin: {original: \" trees \", offset: 1, length: 5}}"
                + "alternatives({\"trees\": 1.0, \"tree\": 0.7}))"
                + ")");
    }

    @Test
    void testFuzzy() {
        parseAndConfirm("foo contains fuzzy(\"a\")");
    }

    @Test
    void testFuzzyAnnotations() {
        parseAndConfirm("foo contains ({maxEditDistance: 3}fuzzy(\"a\"))");
        parseAndConfirm("foo contains ({maxEditDistance: 3, prefixLength: 5}fuzzy(\"a\"))");
        parseAndConfirm("foo contains ({maxEditDistance: 3, prefixLength: 5, prefix: true}fuzzy(\"a\"))");
        parseAndConfirm("foo contains ({prefixLength: 5, prefix: true}fuzzy(\"a\"))");
        parseAndConfirm("foo contains ({maxEditDistance: 3, prefix: true}fuzzy(\"a\"))");
        parseAndConfirm("foo contains ({prefix: true}fuzzy(\"a\"))");
        parseAndConfirm("foo contains ({label: \"l\"}fuzzy(\"a\"))");
        parseAndConfirm("foo contains ({filter: true, ranked: false, label: \"l\", weight: 50}fuzzy(\"a\"))");
        parseAndConfirm("foo contains ({label: \"l\", maxEditDistance: 3, prefix: true}fuzzy(\"a\"))");
    }

    @Test
    void testIn() {
        parser = new YqlParser(new ParserEnvironment().setIndexFacts(createIndexFactsForInTest()));
        parseAndConfirm("field in (2, 3)");
        parseAndConfirm("field in (9000000000L, 12000000000L)");
        parseAndConfirm("string in (\"a\", \"b\")");
        parseAndConfirm("({filter: true, ranked: false, label: \"color\", weight: 250}string in (\"a\", \"b\"))");
        parseAndConfirm("({filter: true, ranked: false, label: \"yr\", weight: 250}field in (2, 3))");
    }

    @Test
    void testSerializeFrenchLanguageAnnotation() {
        WordItem word = new WordItem("hello", "foo");
        word.setLanguage(Language.FRENCH);
        String serialized = VespaSerializer.serialize(word);
        assertTrue(serialized.contains("language: \"fr\""),
                "Serialized output should contain language annotation: " + serialized);
    }

    @Test
    void testSerializeEnglishLanguageAnnotation() {
        WordItem word = new WordItem("hello", "foo");
        word.setLanguage(Language.ENGLISH);
        String serialized = VespaSerializer.serialize(word);
        assertTrue(serialized.contains("language: \"en\""),
                "Serialized output should contain language annotation: " + serialized);
    }

    @Test
    void testSerializeUnknownLanguageNoAnnotation() {
        WordItem word = new WordItem("hello", "foo");
        // Language is UNKNOWN by default
        assertEquals(Language.UNKNOWN, word.getLanguage());
        String serialized = VespaSerializer.serialize(word);
        assertFalse(serialized.contains("language:"),
                "Serialized output should NOT contain language annotation: " + serialized);
    }

    @Test
    void testRoundTripLanguageAnnotation() {
        // Parse YQL with language annotation, serialize, and check it round-trips
        parseAndConfirm("foo contains ({language: \"fr\"}\"hello\")");
    }
}
