// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.querytransform.test;

import com.yahoo.component.chain.Chain;
import com.yahoo.language.Language;
import com.yahoo.prelude.Index;
import com.yahoo.prelude.IndexFacts;
import com.yahoo.prelude.IndexModel;
import com.yahoo.prelude.SearchDefinition;
import com.yahoo.prelude.query.AndItem;
import com.yahoo.prelude.query.WordItem;
import com.yahoo.prelude.querytransform.StemmingSearcher;
import com.yahoo.search.Query;
import com.yahoo.search.Searcher;
import com.yahoo.search.searchchain.Execution;
import com.yahoo.search.test.QueryTestCase;
import com.yahoo.search.yql.MinimalQueryInserter;
import com.yahoo.search.yql.LinguisticsParserTester.MockLinguistics;
import com.yahoo.search.yql.LinguisticsParserTester.MockTokenizer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests that a query with no language (e.g. model.language=none) still segments and stems
 * terms in fields with a linguistics profile, since a profile can be defined without a language.
 */
public class LanguageNoneTestCase {

    private final MockTokenizer tokenizer = new MockTokenizer();
    private final MockLinguistics linguistics = new MockLinguistics(tokenizer);
    private final IndexFacts indexFacts = createIndexFacts();

    private static IndexFacts createIndexFacts() {
        var sd = new SearchDefinition("test");
        var title = new Index("title");
        title.setLinguisticsProfile("titleProfile");
        title.setStemMode("BEST");
        sd.addIndex(title);
        var plain = new Index("plain");
        plain.setStemMode("BEST");
        sd.addIndex(plain);
        return new IndexFacts(new IndexModel(sd));
    }

    private Execution.Context context() {
        return Execution.Context.createContextStub(indexFacts, linguistics);
    }

    @Test
    void termsInFieldsWithProfileAreSegmentedWithoutLanguage() {
        tokenizer.putTokens("titleProfile", "看護師", "看護", "師");
        Query query = new Query(QueryTestCase.httpEncode("/search?model.language=none&type=all&query=title:看護師 plain:看護師"));
        query.getModel().setExecution(new Execution(context()));
        assertEquals(Language.UNKNOWN, query.getModel().getParsingLanguage());
        assertEquals("AND (SAND title:看護 title:師) plain:看護師", query.getModel().getQueryTree().toString());
    }

    @Test
    void termsInDefaultIndexWithProfileAreSegmentedWithoutLanguage() {
        tokenizer.putTokens("titleProfile", "看護師", "看護", "師");
        Query query = new Query(QueryTestCase.httpEncode("/search?model.language=none&type=all&default-index=title&query=看護師"));
        query.getModel().setExecution(new Execution(context()));
        assertEquals("SAND title:看護 title:師", query.getModel().getQueryTree().toString());
    }

    @Test
    void termsInFieldsWithProfileAreStemmedWithoutLanguage() {
        tokenizer.putTokens("titleProfile", "nurses", "nurse");
        Query query = new Query(QueryTestCase.httpEncode("/search?model.language=none"));
        AndItem root = new AndItem();
        root.addItem(new WordItem("nurses", "title", true));
        root.addItem(new WordItem("nurses", "plain", true));
        query.getModel().getQueryTree().setRoot(root);
        new Execution(new Chain<Searcher>(new StemmingSearcher(linguistics)), context()).search(query);
        assertEquals(Language.UNKNOWN, query.getModel().getParsingLanguage());
        assertEquals("AND title:nurse plain:nurses", query.getModel().getQueryTree().toString());
    }

    @Test
    void yqlTermsInFieldsWithProfileAreSegmentedAndStemmedWithoutLanguage() {
        tokenizer.putTokens("titleProfile", "看護師", "看護", "師");
        tokenizer.putTokens("titleProfile", "nurses", "nurse");
        Query query = yqlQuery("title contains text(\"看護師\") and title contains \"nurses\" and plain contains \"nurses\"");
        assertEquals("AND (WEAKAND title:看護 title:師) title:nurse plain:nurses",
                     query.getModel().getQueryTree().toString());
    }

    @Test
    void termsWithExplicitLanguageAreStemmedWithoutQueryLanguage() {
        Query query = yqlQuery("plain contains ({language:\"en\"}\"nurses\") and plain contains \"nurses\"");
        assertEquals("AND plain:nurse plain:nurses", query.getModel().getQueryTree().toString());
    }

    @Test
    void queryAssignedProfileAppliesToFieldsWithoutProfile() {
        tokenizer.putTokens("queryProfile", "nurses", "nurse");
        Query query = yqlQuery("plain contains ({grammar.profile:\"queryProfile\"}text(\"nurses\"))");
        assertEquals("WEAKAND plain:nurse", query.getModel().getQueryTree().toString());
    }

    @Test
    void noStemmingIsRespectedWithoutLanguage() {
        tokenizer.putTokens("titleProfile", "nurses", "nurse");
        Query query = new Query(QueryTestCase.httpEncode("/search?model.language=none&nostemming=true"));
        query.getModel().getQueryTree().setRoot(new WordItem("nurses", "title", true));
        new Execution(new Chain<Searcher>(new StemmingSearcher(linguistics)), context()).search(query);
        assertEquals("title:nurses", query.getModel().getQueryTree().toString());
    }

    private Query yqlQuery(String where) {
        return yqlQuery(where, "");
    }

    /** Parses the given YQL where clause with model.language=none, and stems the result */
    private Query yqlQuery(String where, String extraParameters) {
        Query query = new Query("/search?model.language=none&yql=" +
                                QueryTestCase.httpEncode("select * from sources * where " + where) +
                                extraParameters);
        new Execution(new Chain<Searcher>(new MinimalQueryInserter(linguistics), new StemmingSearcher(linguistics)),
                      context()).search(query);
        assertEquals(Language.UNKNOWN, query.getModel().getParsingLanguage());
        return query;
    }

}
