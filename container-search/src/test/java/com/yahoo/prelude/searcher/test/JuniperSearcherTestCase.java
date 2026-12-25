// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.searcher.test;

import static com.yahoo.prelude.searcher.test.JuniperSearcherTester.createExecution;
import static com.yahoo.prelude.searcher.test.JuniperSearcherTester.createResult;
import static com.yahoo.prelude.searcher.test.JuniperSearcherTester.createSearchChain;
import static com.yahoo.prelude.searcher.test.JuniperSearcherTester.createSearcher;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.yahoo.component.chain.Chain;
import com.yahoo.data.access.simple.Value;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.prelude.fastsearch.FastHit;
import com.yahoo.search.Searcher;
import com.yahoo.search.result.Hit;
import com.yahoo.search.result.Relevance;
import com.yahoo.search.schema.DocumentSummary;
import com.yahoo.search.schema.Schema;
import com.yahoo.search.schema.SchemaInfo;
import com.yahoo.search.searchchain.testutil.DocumentSourceSearcher;
import com.yahoo.search.searchchain.Execution;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Tests juniper highlighting
 *
 * @author Steinar Knutsen
 */
public class JuniperSearcherTestCase {

    @Test
    void testFieldRewriting() {
        Result check = createResult("\u001FXYZ\u001F\u001EQWE\u001FJKL\u001FASD&");
        assertEquals(1, check.getHitCount());
        assertEquals("<hi>XYZ</hi><sep />QWE<hi>JKL</hi>ASD&",
                check.hits().get(0).getField("dynteaser").toString());
        check = createResult("a&b&c");
        assertEquals(1, check.getHitCount());
        assertEquals("a&b&c",
                check.hits().get(0).getField("dynteaser").toString());
    }

    @Test
    void test_field_rewriting_for_array_of_string_field() {
        var content = new Value.ArrayValue()
                .add("\u001Faaa\u001F\u001Ebbb\u001Fccc\u001Fddd")
                .add("\u001Feee\u001F\u001Efff\u001Fggg\u001Fhhh");
        Result check = createResult(content);
        assertEquals(1, check.getHitCount());
        assertEquals("[\"<hi>aaa</hi><sep />bbb<hi>ccc</hi>ddd\",\"<hi>eee</hi><sep />fff<hi>ggg</hi>hhh\"]",
                check.hits().get(0).getField("dynteaser").toString());
    }

    @Test
    void testNoRewritingDueToSearchDefinition() {
        Result check = createResult("two", "\u001FXYZ\u001F\u001EQWE\u001FJKL\u001FASD&", true);
        assertEquals(1, check.getHitCount());
        assertEquals("\u001FXYZ\u001F\u001EQWE\u001FJKL\u001FASD&",
                check.hits().get(0).getField("dynteaser").toString());
        check = createResult("a&b&c");
        assertEquals(1, check.getHitCount());
        assertEquals("a&b&c",
                check.hits().get(0).getField("dynteaser").toString());
    }

    @Test
    void testBoldingEquals() {
        assertNotEquals(new Query("?query=12"), new Query("?query=12&bolding=false"));
    }

    @Test
    void testUnboldedRewriting() {
        Result check = createResult("one", "\u001FXYZ\u001F\u001EQWE\u001FJKL\u001FASD&", false);
        assertEquals(1, check.getHitCount());
        assertEquals("XYZ...QWEJKLASD&",
                check.hits().get(0).getField("dynteaser").toString());
    }

    @Test
    void testAnnotatedSummaryFields() {
        Result check = createResult("\uFFF9Feeding\uFFFAfeed\uFFFB \u001F\uFFF9documents\uFFFAdocument\uFFFB\u001F into Vespa \uFFF9is\uFFFAbe\u001Eincrement of a set of \u001F\uFFF9documents\uFFFAdocument\uFFFB\u001F fed into Vespa \uFFF9is\u001Efloat in XML when \u001Fdocument\u001F attribute \uFFF9is\uFFFAbe\uFFFB int\u001E");
        assertEquals(1, check.getHitCount());
        assertEquals("Feeding <hi>documents</hi> into Vespa is<sep />increment of a set of <hi>documents</hi> fed into Vespa <sep />float in XML when <hi>document</hi> attribute is int<sep />", check.hits().get(0).getField("dynteaser").toString());

        check = createResult("one", "\uFFF9Feeding\uFFFAfeed\uFFFB \u001F\uFFF9documents\uFFFAdocument\uFFFB\u001F into Vespa \uFFF9is\uFFFAbe\u001Eincrement of a set of \u001F\uFFF9documents\uFFFAdocument\uFFFB\u001F fed into Vespa \uFFF9is\u001Efloat in XML when \u001Fdocument\u001F attribute \uFFF9is\uFFFAbe\uFFFB int\u001E", false);
        assertEquals(1, check.getHitCount());
        assertEquals("Feeding documents into Vespa is...increment of a set of documents fed into Vespa ...float in XML when document attribute is int...", check.hits().get(0).getField("dynteaser").toString());

        check = createResult("\u001ecommon the term \uFFF9is\uFFFAbe\uFFFB within the set of \u001f\uFFF9documents\uFFFAdocument\uFFFB\u001f. Hence, unusual \uFFF9terms\uFFFAterm\uFFFB or \uFFF9phrases\uFFFAphrase\u001eadded\uFFFAadd\uFFFB to as a remedy). Each of the \u001fdocument\u001f \uFFF9fields\uFFFAfield\uFFFB in a catalog can be \uFFF9given\u001e");
        assertEquals(1, check.getHitCount());
        assertEquals("<sep />common the term is within the set of <hi>documents</hi>. Hence, unusual terms or phrases<sep /> to as a remedy). Each of the <hi>document</hi> fields in a catalog can be <sep />", check.hits().get(0).getField("dynteaser").toString());

        check = createResult("\u001e\uFFF9is\uFFFAbe\uFFFB within the set of \u001f\uFFF9documents\uFFFAdocument\uFFFB\u001f. \uFFF9phrases\uFFFAphrase\uFFFB\u001E\uFFFAadd\uFFFB to as a remedy). Each of the \u001fdocument\u001f \uFFF9fields\uFFFAfield\uFFFB in a catalog can be \uFFF9given\uFFFA\u001e");
        assertEquals(1, check.getHitCount());
        assertEquals("<sep />is within the set of <hi>documents</hi>. phrases<sep /> to as a remedy). Each of the <hi>document</hi> fields in a catalog can be given<sep />", check.hits().get(0).getField("dynteaser").toString());

        check = createResult("\u001eis\uFFFAbe\uFFFB within the set of \u001f\uFFF9documents\uFFFAdocument\uFFFB\u001f. \uFFF9phrases\uFFFAphrase\u001Eadd\uFFFB to as a remedy). Each of the \u001fdocument\u001f \uFFF9fields\uFFFAfield\uFFFB in a catalog can be \uFFF9given\u001e");
        assertEquals(1, check.getHitCount());
        assertEquals("<sep /> within the set of <hi>documents</hi>. phrases<sep /> to as a remedy). Each of the <hi>document</hi> fields in a catalog can be <sep />", check.hits().get(0).getField("dynteaser").toString());

        check = createResult("\u001e\uFFFAbe\uFFFB within the set of \u001f\uFFF9documents\uFFFAdocument\uFFFB\u001f. \uFFF9phrases\uFFFA\u001E\uFFFA\uFFFB to as a remedy). Each of the \u001fdocument\u001f \uFFF9fields\uFFFAfield\uFFFB in a catalog can be \uFFF9\u001e");
        assertEquals(1, check.getHitCount());
        assertEquals("<sep /> within the set of <hi>documents</hi>. phrases<sep /> to as a remedy). Each of the <hi>document</hi> fields in a catalog can be <sep />", check.hits().get(0).getField("dynteaser").toString());

        check = createResult("\u001e\uFFFAbe\uFFFB within the set of \u001f\uFFF9documents\uFFFAdocument\uFFFB\u001f\uFFF9phrases\uFFFA\u001E\uFFFA\uFFFB to as a remedy). Each of the \u001fdocument\u001f \uFFF9fields\uFFFAfield\uFFFB in a catalog can be \uFFF9\u001e");
        assertEquals(1, check.getHitCount());
        assertEquals("<sep /> within the set of <hi>documents</hi>phrases<sep /> to as a remedy). Each of the <hi>document</hi> fields in a catalog can be <sep />", check.hits().get(0).getField("dynteaser").toString());

        check = createResult("\u001e\uFFFAbe\uFFFB within the set of \uFFF9documents\uFFFAdocument\uFFFB\uFFF9phrases\uFFFA\u001E\uFFFA\uFFFB to as a remedy). Each of the \u001fdocument\u001f \uFFF9fields\uFFFAfield\uFFFB in a catalog can be \uFFF9\u001e");
        assertEquals(1, check.getHitCount());
        assertEquals("<sep /> within the set of documentsphrases<sep /> to as a remedy). Each of the <hi>document</hi> fields in a catalog can be <sep />", check.hits().get(0).getField("dynteaser").toString());
    }

    @Test
    void testThatIncompleteAnnotationWithHighlightIsIgnored() {
        // Look at bug 5707026 for details.
        {
            Result check = createResult("of\u001e\u001fyahoo\u001f\uFFFB! \uFFF9Angels\uFFFAangels\uFFFB \uFFF9\u001fYahoo\u001f\uFFFA\u001fyahoo\u001f\uFFFB! \uFFF9Angles\uFFFAangels\uFFFB \uFFF9is\uFFFAbe\u001e");
            assertEquals(1, check.getHitCount());
            assertEquals("of<sep />! Angels <hi>Yahoo</hi>! Angles is<sep />",
                    check.hits().get(0).getField("dynteaser").toString());
        }
        {
            Result check = createResult("\u001e\u001fY\u001f\uFFFA\u001fy\u001f\uFFFB! \uFFF9News\uFFFAnews\uFFFB \uFFF9RSS\uFFFArss\uFFFB \uFFF9\u001fY\u001f\uFFFA\u001fy\u001f\uFFFB!\u001e");
            assertEquals(1, check.getHitCount());
            assertEquals("<sep />! News RSS <hi>Y</hi>!<sep />",
                    check.hits().get(0).getField("dynteaser").toString());
        }
    }

    @Test
    void testThatIncompleteAnnotationWithHighlightAtTheBeginningIsIgnored() {
        {
            Result check = createResult("\u001e\u001fIncomplete\uFFFAincomplete\uFFFB\u001f \uFFF9Original\uFFFAstemmed\uFFFB\u001e");
            assertEquals(1, check.getHitCount());
            assertEquals("<sep /> Original<sep />", check.hits().get(0).getField("dynteaser").toString());
        }
        {
            Result check = createResult("\u001e\u001f\uFFFAincomplete\uFFFB\u001f \uFFF9Original\uFFFAstemmed\uFFFB\u001e");
            assertEquals(1, check.getHitCount());
            assertEquals("<sep /> Original<sep />", check.hits().get(0).getField("dynteaser").toString());
        }
        {
            Result check = createResult("\u001e\u001fincomplete\uFFFB\u001f \uFFF9Original\uFFFAstemmed\uFFFB\u001e");
            assertEquals(1, check.getHitCount());
            assertEquals("<sep /> Original<sep />", check.hits().get(0).getField("dynteaser").toString());
        }
    }

    @Test
    void testThatIncompleteAnnotationWithHighlightAtTheEndIsIgnored() {
        {
            Result check = createResult("\u001e\uFFF9Original\uFFFAstemmed\uFFFB \u001f\uFFF9Incomplete\uFFFAincomplete\u001f\u001e");
            assertEquals(1, check.getHitCount());
            assertEquals("<sep />Original <sep />", check.hits().get(0).getField("dynteaser").toString());
        }
        {
            Result check = createResult("\u001e\uFFF9Original\uFFFAstemmed\uFFFB \u001f\uFFF9Incomplete\uFFFA\u001f\u001e");
            assertEquals(1, check.getHitCount());
            assertEquals("<sep />Original <sep />", check.hits().get(0).getField("dynteaser").toString());
        }
        {
            Result check = createResult("\u001e\uFFF9Original\uFFFAstemmed\uFFFB \u001f\uFFF9Incomplete\u001f\u001e");
            assertEquals(1, check.getHitCount());
            assertEquals("<sep />Original <sep />", check.hits().get(0).getField("dynteaser").toString());
        }
    }

    @Test
    void testExplicitTwoPhase() {
        Chain<Searcher> searchChain = createSearchChain("one", "\u001e\uFFFAbe\uFFFB within the set of \u001f\uFFF9documents\uFFFAdocument\uFFFB\u001f. \uFFF9phrases\uFFFA\u001E\uFFFA\uFFFB to as a remedy). Each of the \u001fdocument\u001f \uFFF9fields\uFFFAfield\uFFFB in a catalog can be \uFFF9\u001e");
        Query q = new Query("?query=12");
        Result check = createExecution(searchChain).search(q);
        assertEquals(1, check.getHitCount());
        assertNull(check.hits().get(0).getField("dynteaser"));
        createExecution(searchChain).fill(check);
        assertEquals(1, check.getHitCount());
        assertEquals("<sep /> within the set of <hi>documents</hi>. phrases<sep /> to as a remedy). Each of the <hi>document</hi> fields in a catalog can be <sep />", check.hits().get(0).getField("dynteaser").toString());
    }

    @Test
    void testCompoundWordsBolding() {
        Result check = createResult("\u001eTest \u001fkommunikations\u001f\u001ffehler\u001f");
        assertEquals(1, check.getHitCount());
        assertEquals("<sep />Test <hi>kommunikationsfehler</hi>",  check.hits().get(0).getField("dynteaser").toString());
    }

    @Test
    void testHighlightFieldsFromSchemaInfo() {
        var schema = new Schema.Builder("three")
                .add(new DocumentSummary.Builder("first")
                             .add(new DocumentSummary.Field.Builder("inFirst", "string").setHighlight(true).build())
                             .add(new DocumentSummary.Field.Builder("inBoth", "string").setHighlight(true).build())
                             .add(new DocumentSummary.Field("plain", "string"))
                             .build())
                .add(new DocumentSummary.Builder("second")
                             .add(new DocumentSummary.Field.Builder("inBoth", "string").setHighlight(true).build())
                             .add(new DocumentSummary.Field.Builder("inSecond", "string").setHighlight(true).build())
                             .build())
                .build();
        var schemaInfo = new SchemaInfo(List.of(schema), List.of());
        String raw = "\u001Fa\u001F\u001Eb";
        var highlighted = List.of("inFirst", "inBoth", "inSecond");
        var fields = List.of("inFirst", "inBoth", "inSecond", "plain");

        Hit bolded = highlight(schemaInfo, "three", fields, raw, true);
        for (String field : highlighted)
            assertEquals("<hi>a</hi><sep />b", bolded.getField(field).toString(), field);
        assertEquals(raw, bolded.getField("plain").toString(), "fields without highlight are not touched");

        Hit unbolded = highlight(schemaInfo, "three", fields, raw, false);
        for (String field : highlighted)
            assertEquals("a...b", unbolded.getField(field).toString(), field);
        assertEquals(raw, unbolded.getField("plain").toString(), "fields without highlight are not touched");

        Hit otherSchema = highlight(schemaInfo, "four", fields, raw, true);
        for (String field : fields)
            assertEquals(raw, otherSchema.getField(field).toString(), "unknown schemas are not touched");
    }

    private Hit highlight(SchemaInfo schemaInfo, String schemaName, List<String> fieldNames, String content, boolean bolding) {
        var searcher = createSearcher(schemaInfo);
        var docsource = new DocumentSourceSearcher();
        Query query = new Query(bolding ? "?query=12" : "?query=12&bolding=false");
        Result r = new Result(query);
        FastHit hit = new FastHit();
        hit.setId("http://abc.html");
        hit.setRelevance(new Relevance(1));
        hit.setField(Hit.SDDOCNAME_FIELD, schemaName);
        for (String fieldName : fieldNames)
            hit.setField(fieldName, content);
        r.hits().add(hit);
        docsource.addResult(query, r);
        Execution execution = createExecution(new Chain<>(searcher, docsource));
        Result result = execution.search(query);
        execution.fill(result);
        assertEquals(1, result.getHitCount());
        return result.hits().get(0);
    }

}
