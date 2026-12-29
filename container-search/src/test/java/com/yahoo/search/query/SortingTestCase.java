// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.query;

import com.ibm.icu.lang.UScript;
import com.ibm.icu.text.Collator;
import com.ibm.icu.text.RuleBasedCollator;
import com.ibm.icu.util.ULocale;
import com.yahoo.prelude.Index;
import com.yahoo.prelude.IndexFacts;
import com.yahoo.prelude.IndexModel;
import com.yahoo.prelude.SearchDefinition;
import com.yahoo.processing.IllegalInputException;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.search.result.Hit;
import com.yahoo.search.result.HitGroup;
import com.yahoo.search.searchchain.Execution;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * @author baldersheim
 */
public class SortingTestCase {

    @Test
    void validAttributeName() {
        assertNotNull(Sorting.fromString("a"));
        assertNotNull(Sorting.fromString("_a"));
        assertNotNull(Sorting.fromString("+a"));
        assertNotNull(Sorting.fromString("-a"));
        assertNotNull(Sorting.fromString("a.b"));
        try {
            assertNotNull(Sorting.fromString("-1"));
            fail("'-1' should not be allowed as attribute name.");
        } catch (IllegalArgumentException e) {
            assertEquals("Illegal attribute name '1' for sorting. Requires '[\\[]*[a-zA-Z_][\\.a-zA-Z0-9_-]*[\\]]*'",
                         e.getMessage());
        } catch (Exception e) {
            fail("I only expect 'IllegalArgumentException', not: + " + e.toString());
        }
    }

    @Test
    void aliasesAreRecognized() {
        Query query = new Query();
        var schema = new SearchDefinition("test");
        schema.addIndex(new Index("a"));
        schema.addAlias("aliasOfA", "a");
        Execution execution = new Execution(Execution.Context.createContextStub(new IndexFacts(new IndexModel(schema))));
        query.getModel().setExecution(execution);
        assertEquals("a", new Sorting("aliasOfA", query).fieldOrders().get(0).getFieldName());
    }

    @Test
    void requireThatChineseSortCorrect() {
        requireThatChineseHasCorrectRules(Collator.getInstance(new ULocale("zh")));
        Sorting ch = Sorting.fromString("uca(a,zh)");
        assertEquals(1, ch.fieldOrders().size());
        Sorting.FieldOrder fo = ch.fieldOrders().get(0);
        assertInstanceOf(Sorting.UcaSorter.class, fo.getSorter());
        Sorting.UcaSorter uca = (Sorting.UcaSorter) fo.getSorter();
        requireThatChineseHasCorrectRules(uca.getCollator());
        Sorting.AttributeSorter sorter = fo.getSorter();
        assertTrue(sorter.compare("a", "b") < 0);
        assertTrue(sorter.compare("a", "a\u81EA") < 0);
        assertTrue(sorter.compare("\u81EA", "a") < 0);
    }

    private void requireThatArabicHasCorrectRules(Collator col) {
        final int[] reorderCodes = {UScript.ARABIC};
        assertEquals("6.2.0.0", col.getUCAVersion().toString());
        assertEquals("58.0.0.6", col.getVersion().toString());
        assertEquals(Arrays.toString(reorderCodes), Arrays.toString(col.getReorderCodes()));
        assertTrue(col.compare("a", "b") < 0);
        assertTrue(col.compare("a", "aس") < 0);
        assertFalse(col.compare("س", "a") < 0);

        assertEquals(" [reorder Arab]&ت<<ة<<<ﺔ<<<ﺓ&ي<<ى<<<ﯨ<<<ﯩ<<<ﻰ<<<ﻯ<<<ﲐ<<<ﱝ", ((RuleBasedCollator) col).getRules());
        assertFalse(col.compare("س", "a") < 0);
    }

    private void requireThatChineseHasCorrectRules(Collator col) {
        final int[] reorderCodes = {UScript.HAN};
        assertEquals("18.0.0.0", col.getUCAVersion().toString());
        assertEquals("153.144.49.0", col.getVersion().toString());
        assertEquals(Arrays.toString(reorderCodes), Arrays.toString(col.getReorderCodes()));

        assertNotEquals("", ((RuleBasedCollator) col).getRules());
    }

    @Test
    @Disabled
    void requireThatArabicSortCorrect() {
        requireThatArabicHasCorrectRules(Collator.getInstance(new ULocale("ar")));
        Sorting ar = Sorting.fromString("uca(a,ar)");
        assertEquals(1, ar.fieldOrders().size());
        Sorting.FieldOrder fo = ar.fieldOrders().get(0);
        assertInstanceOf(Sorting.UcaSorter.class, fo.getSorter());
        Sorting.UcaSorter uca = (Sorting.UcaSorter) fo.getSorter();
        requireThatArabicHasCorrectRules(uca.getCollator());
        Sorting.AttributeSorter sorter = fo.getSorter();
        assertTrue(sorter.compare("a", "b") < 0);
        assertTrue(sorter.compare("a", "aس") < 0);
        assertTrue(sorter.compare("س", "a") < 0);
    }

    private static String encodedSpec(String spec) {
        return Sorting.fromString(spec).toSerialForm();
    }

    private static String failedSpec(String spec) {
        var e = assertThrows(IllegalInputException.class, () -> { Sorting.fromString(spec); });
        return e.getMessage();
    }

    @Test
    void requireExpectedEncodedSortSpec() {
        /*
         * If ValidateSortingSearcher doesn't update the Sorting instance with info from attribute config, e.g.
         * when using streaming search, then the default sort order is descending.
         */
        assertEquals("-a", encodedSpec("a"));
        assertEquals("-a", encodedSpec("-a"));
        assertEquals("+a", encodedSpec("+a"));
        assertEquals("-lowercase(a)", encodedSpec("lowercase(a)"));
        assertEquals("-lowercase(a)", encodedSpec("-lowercase(a)"));
        assertEquals("+lowercase(a)", encodedSpec("+lowercase(a)"));
        assertEquals("+lowercase(a)", encodedSpec("+LOWERCASE(a)"));
        assertEquals("-a", encodedSpec("raw(a)"));
        assertEquals("-a", encodedSpec("-raw(a)"));
        assertEquals("+a", encodedSpec("+raw(a)"));
        assertEquals("-a +b", encodedSpec("-a +b"));
        assertEquals("-a +lowercase(b)", encodedSpec("-a +lowercase(b)"));
    }

    @Test
    void requireMissingFunctionIsHandled() {
        assertEquals("-a", encodedSpec("missing(a,default)"));
        assertEquals("-missing(a,first)", encodedSpec("missing(a,first)"));
        assertEquals("-missing(a,first)", encodedSpec("-missing(a,first)"));
        assertEquals("-missing(lowercase(a),first)", encodedSpec("-missing(lowercase(a),first)"));
        assertEquals("+missing(a,first)", encodedSpec("+missing(a,first)"));
        assertEquals("+missing(a,first)", encodedSpec("+MISSING(a,FIRST)"));
        assertEquals("-missing(a,last)", encodedSpec("missing(a,last)"));
        assertEquals("-missing(a,as,default)", encodedSpec("missing(a,as,default)"));
        assertEquals("-missing(a,as,default)", encodedSpec("missing(a,as,\"default\")"));
        assertEquals("-missing(a,as,\"\")", encodedSpec("missing(a,as,)"));
        assertEquals("-missing(a,as,\"quoted \\\\ \\\" default\")",
                     encodedSpec("missing(a,as,\"quoted \\\\ \\\" default\")"));
    }

    @Test
    void requireDetectBadSortSpec() {
        assertEquals("Expected ' ', got 'b' at [lowercase(a)][b]", failedSpec("lowercase(a)b"));
        assertEquals("Expected ')', end of spec reached at [lowercase(a][]", failedSpec("lowercase(a"));
        assertEquals("No sort function specified in '(a)'", failedSpec("(a)"));
        assertEquals("Unknown sort function 'casefold' in 'casefold(a)'", failedSpec("casefold(a)"));
        assertEquals("Expected '\"', end of spec reached at [missing(a,as,\"default)][]",
                     failedSpec("missing(a,as,\"default)"));
        assertEquals("Expected '\\' or '\"', got 'n' at [missing(a,as,\"bad \\][n default\")]",
                     failedSpec("missing(a,as,\"bad \\n default\")"));
        assertEquals("Unknown missing policy 'before' at [missing(a,before][,default)]",
                     failedSpec("missing(a,before,default)"));
    }

    @Test
    void featureSortIsParsedAndSerializedCanonically() {
        assertEquals("+feature(foo)", encodedSpec("feature(foo)"));
        assertEquals("+feature(foo)", encodedSpec("+feature(foo)"));
        assertEquals("-feature(foo)", encodedSpec("-feature(foo)"));
        assertEquals("+feature(foo)", encodedSpec("FeAtUrE(foo)"));
        assertEquals("+feature(foo) -feature(bar) +a", encodedSpec("+feature(foo) -feature(bar) +a"));
        assertInstanceOf(Sorting.FeatureSorter.class, Sorting.fromString("feature(foo)").fieldOrders().get(0).getSorter());
        assertEquals(Sorting.Order.ASCENDING, Sorting.fromString("feature(foo)").fieldOrders().get(0).getSortOrder());
        assertEquals(Sorting.Order.DESCENDING, Sorting.fromString("-feature(foo)").fieldOrders().get(0).getSortOrder());
    }

    @Test
    void featureSortUndefinedOrderIsNormalizedToAscending() {
        var sorter = new Sorting.FeatureSorter("foo");
        var order = new Sorting.FieldOrder(sorter, Sorting.Order.UNDEFINED);
        assertEquals(Sorting.Order.ASCENDING, order.getSortOrder());
        assertEquals("+feature(foo)", order.toSerialForm(true));

        var attributeOrder = new Sorting.FieldOrder(new Sorting.AttributeSorter("a"), Sorting.Order.UNDEFINED);
        assertEquals(Sorting.Order.UNDEFINED, attributeOrder.getSortOrder());
        attributeOrder.setSorter(new Sorting.FeatureSorter("foo"));
        assertEquals(Sorting.Order.ASCENDING, attributeOrder.getSortOrder());
    }

    @Test
    void featureSortRejectsInvalidInput() {
        assertEquals("Cannot use missing() with feature(...) sorting in 'missing(feature(foo),first)'",
                     failedSpec("missing(feature(foo),first)"));
        assertEquals("Illegal feature name 'foo-bar' for sorting. Requires '[A-Za-z_][A-Za-z0-9_]*'",
                     failedSpec("feature(foo-bar)"));
        assertEquals("Illegal feature name 'foo$' for sorting. Requires '[A-Za-z_][A-Za-z0-9_]*'",
                     failedSpec("feature(foo$)"));
        assertTrue(failedSpec("feature(bm25(title))").contains("Expected ')'"));
        assertEquals("Illegal feature name 'foo.out' for sorting. Requires '[A-Za-z_][A-Za-z0-9_]*'",
                     failedSpec("feature(foo.out)"));
        assertEquals("Illegal feature name '' for sorting. Requires '[A-Za-z_][A-Za-z0-9_]*'",
                     failedSpec("feature()"));
    }

    @Test
    void featureSortEqualsAndHashDifferFromOtherSorters() {
        var feature = new Sorting.FeatureSorter("foo");
        var otherFeature = new Sorting.FeatureSorter("foo");
        var different = new Sorting.FeatureSorter("bar");
        var lowercase = new Sorting.LowerCaseSorter("foo");
        assertEquals(feature, otherFeature);
        assertEquals(feature.hashCode(), otherFeature.hashCode());
        assertNotEquals(feature, different);
        assertNotEquals(feature, lowercase);
        assertNotEquals(feature.hashCode(), lowercase.hashCode());
    }

    @Test
    void attributeSorterEqualityRequiresSameClass() {
        var attribute = new Sorting.AttributeSorter("foo");
        var feature = new Sorting.FeatureSorter("foo");
        var lowercase = new Sorting.LowerCaseSorter("foo");
        var raw = new Sorting.RawSorter("foo");
        var uca = new Sorting.UcaSorter("foo", "en", Sorting.UcaSorter.Strength.PRIMARY);

        assertEquals(attribute, new Sorting.AttributeSorter("foo"));
        assertEquals(feature, new Sorting.FeatureSorter("foo"));
        assertEquals(lowercase, new Sorting.LowerCaseSorter("foo"));
        assertEquals(raw, new Sorting.RawSorter("foo"));
        assertEquals(uca, new Sorting.UcaSorter("foo", "en", Sorting.UcaSorter.Strength.PRIMARY));

        assertNotEquals(attribute, feature);
        assertNotEquals(feature, attribute);
        assertNotEquals(attribute, lowercase);
        assertNotEquals(lowercase, attribute);
        assertNotEquals(attribute, raw);
        assertNotEquals(raw, attribute);
        assertNotEquals(attribute, uca);
        assertNotEquals(uca, attribute);
    }

    @Test
    void featureSortIsNotCanonicalizedAsAnAttributeAlias() {
        Query query = new Query();
        var schema = new SearchDefinition("test");
        schema.addIndex(new Index("a"));
        schema.addAlias("aliasOfA", "a");
        Execution execution = new Execution(Execution.Context.createContextStub(new IndexFacts(new IndexModel(schema))));
        query.getModel().setExecution(execution);
        var sorting = new Sorting("feature(aliasOfA)", query);
        assertEquals("aliasOfA", sorting.fieldOrders().get(0).getFieldName());
        assertInstanceOf(Sorting.FeatureSorter.class, sorting.fieldOrders().get(0).getSorter());
    }

    @Test
    void featureSortSerializesAsCompleteYqlFragment() {
        Query query = new Query("?query=a&sorting=-feature(foo)");
        assertTrue(query.yqlRepresentation().contains("order by [{\"function\": \"feature\"}]foo desc"),
                   query.yqlRepresentation());
        Query ascending = new Query("?query=a&sorting=%2Bfeature(foo)");
        String yql = ascending.yqlRepresentation();
        int orderBy = yql.indexOf("order by ");
        assertTrue(orderBy >= 0, yql);
        assertEquals("[{\"function\": \"feature\"}]foo", yql.substring(orderBy + "order by ".length()));
    }

    @Test
    void hitGroupsAreNotComparedByFeatureOrMapKey() {
        for (String spec : List.of("-m{\"k\"}", "-feature(foo)")) {
            Query query = new Query();
            query.getRanking().setSorting(spec);
            Result result = new Result(query);
            for (int i = 0; i < 2; i++) {
                HitGroup group = new HitGroup("group:root:" + i, 1.0);
                group.setMeta(false); // as groups from grouping
                result.hits().add(group);
            }
            assertEquals("group:root:0", result.hits().get(0).getId().toString());
            assertEquals("group:root:1", result.hits().get(1).getId().toString());
        }
    }

    @Test
    void featureSortFallbackCompareIsRejectedOnCustomHits() {
        Query query = new Query("?query=a&sorting=-feature(foo)");
        Result result = new Result(query);
        result.hits().add(new Hit("id:ns:type::1", 1.0));
        result.hits().add(new Hit("id:ns:type::2", 2.0));
        var e = assertThrows(IllegalInputException.class, () -> result.hits().sort());
        assertTrue(e.getMessage().contains("feature(foo)"), e.getMessage());
    }

    @Test
    void mapSortIsParsedAndSerialized() {
        assertEquals("-m{\"k\"}", encodedSpec("m{\"k\"}"));
        assertEquals("+m{\"k\"} -a", encodedSpec("+m{\"k\"} -a"));
        assertEquals("+lowercase(m{\"k\"})", encodedSpec("+lowercase(m{\"k\"})"));
        assertEquals("+uca(m{\"k\"},en_US,PRIMARY)", encodedSpec("+uca(m{\"k\"},en_US)"));
        assertEquals("+uca(m{\"k\"},en_US,TERTIARY)", encodedSpec("+uca(m{\"k\"},en_US,tertiary)"));
        assertEquals("+missing(m{\"k\"},first)", encodedSpec("+missing(m{\"k\"},first)"));
        assertEquals("+missing(lowercase(m{\"k\"}),as,b)", encodedSpec("+missing(lowercase(m{\"k\"}),as,b)"));

        var raw = Sorting.fromString("+raw(m{\"k\"})");
        assertInstanceOf(Sorting.RawSorter.class, raw.fieldOrders().get(0).getSorter());
        assertEquals("+m{\"k\"}", raw.toSerialForm());

        var sorting = Sorting.fromString("+m{\"k\"}");
        assertEquals("m", sorting.fieldOrders().get(0).getFieldName());
        assertEquals("k", sorting.fieldOrders().get(0).getSorter().getMapKey());
        assertEquals("+m{\"k\"}", sorting.toString());
        assertNull(Sorting.fromString("+m").fieldOrders().get(0).getSorter().getMapKey());
    }

    @Test
    void mapSortKeepsKeysUnchanged() {
        for (String key : List.of("", " ", "a b", "a,b", "a(b)", "{a}", "}", "\"", "\\", "a\\\"b", "+K", "blåbær", "\uD83D\uDE00")) {
            var sorter = new Sorting.AttributeSorter("m");
            sorter.setMapKey(key);
            var sorting = new Sorting(List.of(new Sorting.FieldOrder(sorter, Sorting.Order.ASCENDING)));
            var parsed = Sorting.fromString(sorting.toSerialForm());
            assertEquals(sorting, parsed);
            assertEquals(key, parsed.fieldOrders().get(0).getSorter().getMapKey());
        }
        assertEquals("+m{\"a\\\\b\\\"c\"}", encodedSpec("+m{\"a\\\\b\\\"c\"}"));
    }

    @Test
    void mapSortRejectsInvalidInput() {
        assertEquals("Expected '\"', got 'k' at [m{][k}]", failedSpec("m{k}"));
        assertEquals("Expected '\"', end of spec reached at [m{][]", failedSpec("m{"));
        assertEquals("Expected '}', end of spec reached at [m{\"k\"][]", failedSpec("m{\"k\""));
        assertEquals("Expected '}', got 'x' at [m{\"k\"][x}]", failedSpec("m{\"k\"x}"));
        assertEquals("Expected ' ', got 'x' at [m{\"k\"}][x]", failedSpec("m{\"k\"}x"));
        assertEquals("Expected a field name before '{' at [][{\"k\"}]", failedSpec("{\"k\"}"));
        assertEquals("Map key is not allowed on sort function 'uca' in 'uca{\"k\"}(title)'", failedSpec("uca{\"k\"}(title)"));
        assertEquals("Map key is not allowed on sort function 'missing' in 'missing{\"k\"}(title,first)'",
                     failedSpec("missing{\"k\"}(title,first)"));
        assertEquals("Illegal feature name 'm{' for sorting. Requires '[A-Za-z_][A-Za-z0-9_]*'", failedSpec("feature(m{\"k\"})"));
        assertEquals("Illegal map key for sorting by field 'm': Not a valid text string", failedSpec("m{\"a\0b\"}"));
        assertEquals("Illegal map key for sorting by field 'm': Not a valid text string", failedSpec("m{\"\uD83D\"}"));
        assertThrows(IllegalInputException.class, () -> new Sorting.FeatureSorter("foo").setMapKey("k"));
    }

    @Test
    void bracesAreOnlySpecialAfterAFieldName() {
        assertEquals("+missing(title,as,a{b})", encodedSpec("+missing(title,as,a{b})"));
        assertEquals("+missing(m{\"k\"},as,a{b})", encodedSpec("+missing(m{\"k\"},as,a{b})"));
    }

    @Test
    void mapKeyIsPartOfSorterIdentity() {
        for (String spec : List.of("m", "raw(m)", "lowercase(m)", "uca(m,en_US)")) {
            var plain = Sorting.fromString(spec).fieldOrders().get(0);
            var k1 = Sorting.fromString(spec.replace("m", "m{\"k1\"}")).fieldOrders().get(0);
            var k2 = k1.clone();
            assertEquals(k1, k2);
            assertEquals(k1.hashCode(), k2.hashCode());
            assertEquals("k1", k2.getSorter().getMapKey());
            k2.getSorter().setMapKey("k2");
            assertEquals("k1", k1.getSorter().getMapKey());
            assertNotEquals(k1, k2);
            assertNotEquals(k1.hashCode(), k2.hashCode());
            assertNotEquals(plain, k1);
            assertNotEquals(plain.hashCode(), k1.hashCode());
        }
    }

    @Test
    void mapNameButNotKeyIsCanonicalized() {
        Query query = new Query();
        var schema = new SearchDefinition("test");
        schema.addIndex(new Index("m"));
        schema.addAlias("aliasOfM", "m");
        query.getModel().setExecution(new Execution(Execution.Context.createContextStub(new IndexFacts(new IndexModel(schema)))));
        assertEquals("+lowercase(m{\"aliasOfM\"})", new Sorting("+lowercase(aliasOfM{\"aliasOfM\"})", query).toSerialForm());
    }

    @Test
    void mapSortFallbackCompareIsRejectedOnCustomHits() {
        Query query = new Query();
        query.getRanking().setSorting("-m{\"k\"}");
        Result result = new Result(query);
        result.hits().add(new Hit("id:ns:type::1", 1.0));
        result.hits().add(new Hit("id:ns:type::2", 2.0));
        var e = assertThrows(IllegalInputException.class, () -> result.hits().sort());
        assertEquals("Cannot sort hits by m{\"k\"} without backend sort data", e.getMessage());
    }

}
