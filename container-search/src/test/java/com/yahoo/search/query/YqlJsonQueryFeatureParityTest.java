// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.query;

import com.yahoo.prelude.Index;
import com.yahoo.prelude.query.DocumentFrequency;
import com.yahoo.prelude.query.WordItem;
import com.yahoo.prelude.query.TaggableItem;
import com.yahoo.prelude.IndexFacts;
import com.yahoo.prelude.IndexModel;
import com.yahoo.prelude.SearchDefinition;
import com.yahoo.search.Query;
import com.yahoo.search.query.parser.Parsable;
import com.yahoo.search.query.parser.ParserEnvironment;
import com.yahoo.search.yql.VespaSerializer;
import com.yahoo.search.yql.YqlParser;
import com.yahoo.slime.SlimeUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests feature parity between YQL and JSON query language ({@link SelectParser}).
 *
 * @author johsol
 */
public class YqlJsonQueryFeatureParityTest {

    private YqlParser yqlParser;
    private SelectParser selectParser;

    @BeforeEach
    void setup() {
        var env = new ParserEnvironment().setIndexFacts(createIndexFacts());
        yqlParser = new YqlParser(env);
        selectParser = new SelectParser(env);
    }

    @Test
    void testDocumentFrequency() {
        var yqlWord = (WordItem) yqlParser.parse(new Parsable().setQuery(
                "select * from sources * where title contains ({documentFrequency: {frequency: 13, count: 101}}\"colors\")")).getRoot();
        var json = "{ \"contains\": { \"children\": [\"title\", \"colors\"], \"attributes\": {\"documentFrequency\": {\"frequency\": 13, \"count\": 101}} } }";
        var jsonWord = (WordItem) selectParser.parse(new Parsable().setSelect(new Select(json, "", new Query()))).getRoot();

        assertEquals(Optional.of(new DocumentFrequency(13, 101)), jsonWord.getDocumentFrequency());
        assertEquals(yqlWord.getDocumentFrequency(), jsonWord.getDocumentFrequency());

        Query yqlQuery = new Query();
        yqlQuery.getModel().getQueryTree().setRoot(yqlWord);
        yqlQuery.prepare();
        Query selectQuery = new Query();
        selectQuery.getModel().getQueryTree().setRoot(jsonWord);
        selectQuery.prepare();
        assertEquals(yqlQuery.getRanking().getProperties().get("vespa.term.1.docfreq"),
                     selectQuery.getRanking().getProperties().get("vespa.term.1.docfreq"));
        assertEquals("13", selectQuery.getRanking().getProperties().get("vespa.term.1.docfreq").get(0));
        assertEquals("101", selectQuery.getRanking().getProperties().get("vespa.term.1.docfreq").get(1));
    }

    @Test
    void testSimpleContains() {
        assertWhereParity(
                "title contains 'madonna'",
                "{ 'contains' : ['title', 'madonna'] }");
    }

    @Test
    void testAndQuery() {
        assertWhereParity(
                "title contains 'madonna' and body contains 'saint'",
                "{ 'and' : [ { 'contains' : ['title', 'madonna'] }, { 'contains' : ['body', 'saint'] } ] }");
    }

    @Test
    void testOrQuery() {
        assertWhereParity(
                "title contains 'madonna' or title contains 'saint'",
                "{ 'or' : [ { 'contains' : ['title', 'madonna'] }, { 'contains' : ['title', 'saint'] } ] }");
    }

    @Test
    void testEquals() {
        assertWhereParity("public = true", "{ 'equals' : ['public', true] }");
        assertWhereParity("public = true", "{ 'equals' : { 'field' : 'public', 'value' : true } }");
        assertWhereParity("public = 5", "{ 'equals' : ['public', 5] }");
        assertWhereParity("public = 5", "{ 'equals' : { 'field' : 'public', 'value' : 5 } }");
    }

    @Test
    void testEqualsWithArrayIndex() {
        assertWhereParity("my_numbers[2] = 42",
                "{ 'equals' : { 'field' : 'my_numbers', 'index' : 2, 'value' : 42 } }");
    }

    @Test
    void testNot() {
        assertWhereParity("!(title contains 'madonna')",
                "{ 'not' : { 'contains' : ['title', 'madonna'] } }");
    }

    @Test
    void testAndNot() {
        assertWhereParity("title contains 'madonna' and !(title contains 'saint')",
                "{ 'and_not' : [ { 'contains' : ['title', 'madonna'] }, { 'contains' : ['title', 'saint'] } ] }");
    }

    @Test
    void testRange() {
        assertWhereParity("range(price, 0L, 500L)",
                "{ 'range' : ['price', { '>=': 0, '<=': 500 }] }");
    }

    @Test
    void testRangeOpenBounds() {
        assertWhereParity("price > 0L",
                "{ 'range' : ['price', { '>': 0 }] }");
        assertWhereParity("price < 500L",
                "{ 'range' : ['price', { '<': 500 }] }");
        assertWhereParity("price > 0L and price < 500L",
                "{ 'and' : [ { 'range' : ['price', { '>': 0 }] }, { 'range' : ['price', { '<': 500 }] } ] }");
    }

    @Test
    void testIn() {
        assertWhereParity("field in (42, 22)",
                "{ 'in' : ['field', 42, 22] }");
        assertWhereParity("string in ('a', 'b')",
                "{ 'in' : ['string', 'a', 'b'] }");
    }

    @Test
    void testInWithAnnotations() {
        assertWhereParity("{label: \"color\", ranked: false, weight: 250}string in ('a', 'b')",
                "{ 'in' : { 'children' : ['string', 'a', 'b'], 'attributes' : { 'label' : 'color', 'ranked' : false, 'weight' : 250 } } }");
        assertWhereParity("{label: \"yr\", ranked: false, weight: 250}field in (42, 22)",
                "{ 'in' : { 'children' : ['field', 42, 22], 'attributes' : { 'label' : 'yr', 'ranked' : false, 'weight' : 250 } } }");
    }

    @Test
    void testLabeledJsonInEmitsLabelId() {
        assertJsonInLabelId("color",
                            "{ 'in' : { 'children' : ['string', 'red', 'blue'], 'attributes' : { 'label' : 'color' } } }");
        assertJsonInLabelId("yr",
                            "{ 'in' : { 'children' : ['field', 2020, 2021], 'attributes' : { 'label' : 'yr' } } }");
    }

    private void assertJsonInLabelId(String label, String jsonWhere) {
        var normalizedJson = SlimeUtils.toJson(SlimeUtils.jsonToSlime(jsonWhere));
        var selectTree = selectParser.parse(new Parsable().setSelect(new Select(normalizedJson, "", new Query())));
        var query = new Query();
        query.getModel().getQueryTree().setRoot(selectTree.getRoot());
        query.prepare();
        var item = (TaggableItem) selectTree.getRoot();
        assertEquals(String.valueOf(item.getUniqueID()),
                     query.getRanking().getProperties().get("vespa.label." + label + ".id").get(0));
    }

    @Test
    void testMatches() {
        assertWhereParity("artist matches 'a\\\\.b'",
                "{ 'matches' : ['artist', 'a\\\\.b'] }");
    }

    @Test
    void testPhrase() {
        assertWhereParity("baz contains phrase('a', 'b')",
                "{ 'contains' : ['baz', { 'phrase' : ['a', 'b'] }] }");
    }

    @Test
    void testNear() {
        assertWhereParity("description contains near({implicitTransforms: false}'a', {implicitTransforms: false}'b')",
                "{ 'contains' : ['description', { 'near' : ['a', 'b'] }] }");
    }

    @Test
    void testNearWithDistance() {
        assertWhereParity("description contains ({distance: 5}near({implicitTransforms: false}'a', {implicitTransforms: false}'b'))",
                "{ 'contains' : ['description', { 'near' : { 'children' : ['a', 'b'], 'attributes' : { 'distance' : 5 } } }] }");
    }

    @Test
    void testOnear() {
        assertWhereParity("description contains onear({implicitTransforms: false}'a', {implicitTransforms: false}'b')",
                "{ 'contains' : ['description', { 'onear' : ['a', 'b'] }] }");
    }

    @Test
    void testOnearWithDistance() {
        assertWhereParity("description contains ({distance: 100}onear({implicitTransforms: false}'a', {implicitTransforms: false}'b'))",
                "{ 'contains' : ['description', { 'onear' : { 'children' : ['a', 'b'], 'attributes' : { 'distance' : 100 } } }] }");
    }

    @Test
    void testEquiv() {
        assertWhereParity("fieldName contains equiv('A', 'B')",
                "{ 'contains' : ['fieldName', { 'equiv' : ['A', 'B'] }] }");
    }

    @Test
    void testFuzzy() {
        assertWhereParity("baz contains fuzzy('a b')",
                "{ 'contains' : ['baz', { 'fuzzy' : ['a b'] }] }");
    }

    @Test
    void testFuzzyWithAnnotations() {
        assertWhereParity("baz contains ({maxEditDistance: 3, prefixLength: 10}fuzzy('a b'))",
                "{ 'contains' : ['baz', { 'fuzzy' : { 'children' : ['a b'], 'attributes' : { 'maxEditDistance' : 3, 'prefixLength' : 10 } } }] }");
    }

    @Test
    void testText() {
        assertWhereParity("title contains text('madonna')",
                "{ 'contains' : ['title', { 'text' : 'madonna' }] }");
    }

    @Test
    void testTextWithLanguage() {
        assertWhereParity("title contains ({language: 'en'}text('hello world'))",
                "{ 'contains' : ['title', { 'text' : { 'query' : 'hello world', 'attributes' : { 'language' : 'en' } } }] }");
    }

    @Test
    void testTextWithWeightFilterRanked() {
        assertWhereParity("title contains ({weight: 200, filter: true, ranked: false}text('madonna'))",
                "{ 'contains' : ['title', { 'text' : { 'query' : 'madonna', 'attributes' : { 'weight' : 200, 'filter' : true, 'ranked' : false } } }] }");
    }

    @Test
    void testTextWithStemNormalizeCaseAccentDrop() {
        assertWhereParity("title contains ({stem: false, normalizeCase: false, accentDrop: false}text('madonna'))",
                "{ 'contains' : ['title', { 'text' : { 'query' : 'madonna', 'attributes' : { 'stem' : false, 'normalizeCase' : false, 'accentDrop' : false } } }] }");
    }

    @Test
    void testSameElement() {
        // Struct field with explicit contains
        assertWhereParity("baz contains sameElement(f1 contains 'a', f2 contains 'b')",
                "{ 'contains' : ['baz', { 'sameElement' : [ { 'contains' : ['f1', 'a'] }, { 'contains' : ['f2', 'b'] } ] }] }");
        // Struct field with contains and range
        assertWhereParity("baz contains sameElement(f1 contains 'a', range(f2, 0L, 10L))",
                "{ 'contains' : ['baz', { 'sameElement' : [ { 'contains' : ['f1', 'a'] }, { 'range' : ['f2', { '>=': 0, '<=': 10 }] } ] }] }");
    }

    @Test
    void testSameElementWithLabel() {
        assertWhereParity("baz contains ({label: 'se'}sameElement(f1 contains 'a', f2 contains 'b'))",
                "{ 'contains' : ['baz', { 'sameElement' : { 'children' : [ { 'contains' : ['f1', 'a'] }, { 'contains' : ['f2', 'b'] } ], 'attributes' : { 'label' : 'se' } } }] }");
    }

    @Test
    void testSameElementShorthand() {
        // Shorthand: {"f1": "a"} is equivalent to {"contains": ["f1", "a"]}
        assertWhereParity("baz contains sameElement(f1 contains 'a', f2 contains 'b')",
                "{ 'contains' : ['baz', { 'sameElement' : [ { 'f1' : 'a', 'f2' : 'b' } ] }] }");
    }

    @Test
    void testSameElementWithAndOrChildren() {
        assertWhereParity("description contains sameElement('a' and 'b')",
                "{ 'contains' : ['description', { 'sameElement' : [ { 'and' : [ 'a', 'b' ] } ] }] }");
        assertWhereParity("description contains sameElement('a' or 'b')",
                "{ 'contains' : ['description', { 'sameElement' : [ { 'or' : [ 'a', 'b' ] } ] }] }");
    }

    @Test
    void testSameElementWithNear() {
        assertWhereParity("description contains sameElement({distance: 3}near({implicitTransforms: false}'a', {implicitTransforms: false}'b'))",
                "{ 'contains' : ['description', { 'sameElement' : [ { 'near' : { 'children' : ['a', 'b'], 'attributes' : { 'distance' : 3 } } } ] }] }");
    }

    @Test
    void testSameElementWithPhrase() {
        assertWhereParity("description contains sameElement(phrase('a', 'b'))",
                "{ 'contains' : ['description', { 'sameElement' : [ { 'phrase' : ['a', 'b'] } ] }] }");
    }

    @Test
    void testSameElementWithRank() {
        assertWhereParity("description contains sameElement(rank('a', 'b'))",
                "{ 'contains' : ['description', { 'sameElement' : [ { 'rank' : [ 'a', 'b' ] } ] }] }");
    }

    @Test
    void testRank() {
        assertWhereParity("rank(a contains 'A', b contains 'B')",
                "{ 'rank' : [ { 'contains' : ['a', 'A'] }, { 'contains' : ['b', 'B'] } ] }");
    }

    @Test
    void testWeakAnd() {
        assertWhereParity("weakAnd(a contains 'A', b contains 'B')",
                "{ 'weakAnd' : [ { 'contains' : ['a', 'A'] }, { 'contains' : ['b', 'B'] } ] }");
    }

    @Test
    void testWeakAndWithAnnotations() {
        assertWhereParity("{scoreThreshold: 41, totalTargetHits: 7}weakAnd(a contains 'A', b contains 'B')",
                "{ 'weakAnd' : { 'children' : [ { 'contains' : ['a', 'A'] }, { 'contains' : ['b', 'B'] } ], 'attributes' : { 'scoreThreshold': 41, 'totalTargetHits': 7 } } }");
    }

    @Test
    void testWand() {
        assertWhereParity("wand(description, {'a': 1, 'b': 2})",
                "{ 'wand' : ['description', { 'a': 1, 'b': 2 }] }");
    }

    @Test
    void testWandWithAnnotations() {
        assertWhereParity("[{'scoreThreshold': 13, 'totalTargetHits': 7}]wand(description, {'a': 1, 'b': 2})",
                "{ 'wand' : { 'children' : ['description', { 'a': 1, 'b': 2 }], 'attributes' : { 'scoreThreshold': 13, 'totalTargetHits': 7 } } }");
    }

    @Test
    void testWeightedSet() {
        assertWhereParity("weightedSet(description, {'a': 1, 'b': 2})",
                "{ 'weightedSet' : ['description', { 'a': 1, 'b': 2 }] }");
    }

    @Test
    void testDotProduct() {
        assertWhereParity("dotProduct(description, {'a': 1, 'b': 2})",
                "{ 'dotProduct' : ['description', { 'a': 1, 'b': 2 }] }");
    }

    @Test
    void testPredicate() {
        assertWhereParity("predicate(predicate_field, {'gender': 'male'}, {'age': 23})",
                "{ 'predicate' : ['predicate_field', { 'gender': 'male' }, { 'age': 23 }] }");
    }

    @Test
    void testGeoLocation() {
        assertWhereParity("geoLocation(workplace, 63.418417, 10.433033, '0.5 deg')",
                "{ 'geoLocation' : ['workplace', 63.418417, 10.433033, '0.5 deg'] }");
    }

    @Test
    void testGeoBoundingBox() {
        assertWhereParity("geoBoundingBox('workplace', -63.418, -10.433, 63.5, 10.5)",
                "{ 'geoBoundingBox' : ['workplace', -63.418, -10.433, 63.5, 10.5] }");
    }

    @Test
    void testNearestNeighbor() {
        assertWhereParity("nearestNeighbor(f1field, q2prop)",
                "{ 'nearestNeighbor' : ['f1field', 'q2prop'] }");
    }

    @Test
    void testNearestNeighborWithAnnotations() {
        assertWhereParity("{targetHits: 37, approximate: false, distanceThreshold: 100.5, quantizeQuery: true}nearestNeighbor(f1field, q2prop)",
                "{ 'nearestNeighbor' : { 'children' : ['f1field', 'q2prop'], 'attributes' : { 'targetHits' : 37, 'approximate' : false, 'distanceThreshold' : 100.5, 'quantizeQuery' : true } } }");
    }

    @Test
    void testSparseTensorDotProduct() {
        assertWhereParity("sparseTensorDotProduct(f1field, {'a': 1.5, 'b': -2, 'c': 3})",
                "{ 'sparseTensorDotProduct' : ['f1field', { 'a' : 1.5, 'b' : -2, 'c' : 3 }] }");
        assertWhereParity("{label: 'foo', ranked: false}sparseTensorDotProduct(f1field, {'a': 1.5})",
                "{ 'sparseTensorDotProduct' : { 'children' : ['f1field', { 'a' : 1.5 }], 'attributes' : { 'label' : 'foo', 'ranked' : false } } }");
    }

    @Test
    void testSparseTensorWand() {
        assertWhereParity("sparseTensorWand(f1field, q2prop)",
                "{ 'sparseTensorWand' : ['f1field', 'q2prop'] }");
    }

    @Test
    void testSparseTensorWandWithAnnotations() {
        assertWhereParity("{label: 'foo', ranked: false, targetHits: 37, scoreThreshold: 1.5}sparseTensorWand(f1field, q2prop)",
                "{ 'sparseTensorWand' : { 'children' : ['f1field', 'q2prop'], 'attributes' : { 'label' : 'foo', 'ranked' : false, 'targetHits' : 37, 'scoreThreshold' : 1.5 } } }");
    }

    @Test
    void testTrueClause() {
        assertWhereParity("true", "true");
    }

    @Test
    void testFalseClause() {
        assertWhereParity("false", "false");
    }

    @Test
    void testNestedBooleans() {
        assertWhereParity("(a contains 'A' or b contains 'B') and c contains 'C'",
                "{ 'and' : [ { 'or' : [ { 'contains' : ['a', 'A'] }, { 'contains' : ['b', 'B'] } ] }, { 'contains' : ['c', 'C'] } ] }");
        assertWhereParity("a contains 'A' and (b contains 'B' or c contains 'C')",
                "{ 'and' : [ { 'contains' : ['a', 'A'] }, { 'or' : [ { 'contains' : ['b', 'B'] }, { 'contains' : ['c', 'C'] } ] } ] }");
        assertWhereParity("(a contains 'A' and b contains 'B') or (c contains 'C' and title contains 'D')",
                "{ 'or' : [ { 'and' : [ { 'contains' : ['a', 'A'] }, { 'contains' : ['b', 'B'] } ] }, { 'and' : [ { 'contains' : ['c', 'C'] }, { 'contains' : ['title', 'D'] } ] } ] }");
    }

    @Test
    void testGrouping() {
        assertGroupingParity(
                "all(group(a) each(output(count())))",
                "[ { 'all' : { 'group' : 'a', 'each' : { 'output' : 'count()' } } } ]");
    }

    @Test
    void testGroupingWithMultipleOutputs() {
        assertGroupingParity(
                "all(group(b) each(output(count(), avg(price))))",
                "[ { 'all' : { 'group' : 'b', 'each' : { 'output' : [ 'count()', 'avg(price)' ] } } } ]");
    }

    @Test
    void testGroupingWithPredefinedBuckets() {
        assertGroupingParity(
                "all(group(predefined(price, bucket[1, 2>, bucket[3, 4>)))",
                "[ { 'all' : { 'group' : { 'predefined' : [ 'price', { 'bucket' : [1, 2] }, { 'bucket' : [3, 4] } ] } } } ]");
    }

    @Test
    void testGroupingWithParameters() {
        Map<String, String> parameters = Map.of("pattern", "ba.*", "zones", "x, y");
        Query query = new Query();
        parameters.forEach((name, value) -> query.properties().set(name, value));
        yqlParser.setUserQuery(query);
        yqlParser.parse(new Parsable().setQuery("select * from sources * where true | " +
                                                "all(group(a) filter(regex(@pattern, a) and in(a, @zones)) each(output(count())))"));
        var yqlSteps = yqlParser.getGroupingSteps();

        var json = "[ { 'all' : { 'group' : 'a', 'filter' : 'regex(@pattern, a) and in(a, @zones)', 'each' : { 'output' : 'count()' } } } ]";
        var selectSteps = selectParser.getGroupingSteps(new String(SlimeUtils.toJson(SlimeUtils.jsonToSlime(json))),
                                                        parameters::get);

        assertEquals(1, selectSteps.size());
        assertEquals("all(group(a) filter((regex(\"ba.*\", a) and in(a, \"x\", \"y\"))) each(output(count())))",
                     selectSteps.get(0).getOperation().toString());
        assertEquals(yqlSteps.get(0).getOperation().toString(), selectSteps.get(0).getOperation().toString());
    }

    @Test
    void testSelectFields() {
        // YQL: select id, title from sources * where title contains 'madonna'
        yqlParser.parse(new Parsable().setQuery("select id, title from sources * where title contains 'madonna'"));

        // JSON: { "select": { "fields": ["id", "title"], "where": { "contains": ["title", "madonna"] } } }
        var select = new Select("{ \"contains\": [\"title\", \"madonna\"] }", "", new Query());
        select.setFieldsString("[\"id\", \"title\"]");
        selectParser.parse(new Parsable().setSelect(select));

        assertEquals(yqlParser.getYqlSummaryFields(), selectParser.getSelectSummaryFields(),
                "YqlParser.getYqlSummaryFields() and SelectParser.getSelectSummaryFields() should match");
        assertEquals(Set.of("id", "title"), selectParser.getSelectSummaryFields());
    }

    /** Asserts parity using a where-clause; automatically wraps the YQL in {@code select * from sources * where ...} */
    private void assertWhereParity(String yqlWhereClause, String jsonWhere) {
        assertParity("select * from sources * where " + yqlWhereClause, jsonWhere);
    }

    /** Asserts parity using a full YQL query string and a JSON where-clause. */
    private void assertParity(String yql, String jsonWhere) {
        var yqlTree = yqlParser.parse(new Parsable().setQuery(yql));
        var normalizedJson = SlimeUtils.toJson(SlimeUtils.jsonToSlime(jsonWhere));
        var selectTree = selectParser.parse(new Parsable().setSelect(new Select(normalizedJson, "", new Query())));

        var yqlQuery = new Query();
        yqlQuery.getModel().getQueryTree().setRoot(yqlTree.getRoot());
        var selectQuery = new Query();
        selectQuery.getModel().getQueryTree().setRoot(selectTree.getRoot());

        assertEquals(VespaSerializer.serialize(yqlQuery), VespaSerializer.serialize(selectQuery),
                "YQL and JSON select should produce the same query tree");
    }

    /** Asserts that YQL grouping and JSON select grouping produce the same grouping operations. */
    private void assertGroupingParity(String yqlGrouping, String jsonGrouping) {
        yqlParser.parse(new Parsable().setQuery("select * from sources * where true | " + yqlGrouping));
        var yqlSteps = yqlParser.getGroupingSteps();

        var normalizedJson = SlimeUtils.toJson(SlimeUtils.jsonToSlime(jsonGrouping));
        var selectSteps = selectParser.getGroupingSteps(new String(normalizedJson));

        assertEquals(yqlSteps.size(), selectSteps.size(),
                "YQL and JSON select should produce the same number of grouping steps");
        for (int i = 0; i < yqlSteps.size(); i++) {
            assertEquals(yqlSteps.get(i).getOperation().toString(), selectSteps.get(i).getOperation().toString(),
                    "Grouping step " + i + " should be the same");
        }
    }

    private static IndexFacts createIndexFacts() {
        SearchDefinition sd = new SearchDefinition("default");
        sd.addIndex(new Index("title"));
        sd.addIndex(new Index("body"));
        sd.addIndex(new Index("description"));
        sd.addIndex(new Index("baz"));
        sd.addIndex(new Index("baz.f1"));
        sd.addIndex(new Index("baz.f2"));
        sd.addIndex(new Index("fieldName"));
        sd.addIndex(new Index("artist"));
        sd.addIndex(new Index("a"));
        sd.addIndex(new Index("b"));
        sd.addIndex(new Index("c"));
        sd.addIndex(new Index("public"));
        sd.addIndex(new Index("predicate_field"));
        sd.addIndex(new Index("workplace"));
        sd.addIndex(new Index("f1field"));
        var price = new Index("price");
        price.setInteger(true);
        sd.addIndex(price);
        var field = new Index("field");
        field.setInteger(true);
        sd.addIndex(field);
        var string = new Index("string");
        string.setString(true);
        sd.addIndex(string);
        var myNumbers = new Index("my_numbers");
        myNumbers.setInteger(true);
        sd.addIndex(myNumbers);
        return new IndexFacts(new IndexModel(sd));
    }

}
