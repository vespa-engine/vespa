// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.searcher.test;

import com.yahoo.component.ComponentId;
import com.yahoo.component.chain.Chain;
import com.yahoo.container.QrSearchersConfig;
import com.yahoo.prelude.fastsearch.FastHit;
import com.yahoo.prelude.searcher.JuniperSearcher;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.search.Searcher;
import com.yahoo.search.result.Hit;
import com.yahoo.search.result.Relevance;
import com.yahoo.search.schema.DocumentSummary;
import com.yahoo.search.schema.Schema;
import com.yahoo.search.schema.SchemaInfo;
import com.yahoo.search.searchchain.Execution;
import com.yahoo.search.searchchain.testutil.DocumentSourceSearcher;

import java.util.List;

/**
 * Runs a JuniperSearcher over a single hit with given content in its "dynteaser" field.
 * Schema "one" has three highlighted fields, "dynteaser", "bigteaser" and "otherteaser",
 * and one which is not, "simple"; schema "two" has none.
 *
 * @author arnej
 */
public class JuniperSearcherTester {

    public static SchemaInfo createSchemaInfo() {
        var one = new Schema.Builder("one")
                .add(new DocumentSummary.Builder("default")
                             .add(new DocumentSummary.Field.Builder("dynteaser", "string").setHighlight(true).build())
                             .add(new DocumentSummary.Field.Builder("bigteaser", "string").setHighlight(true).build())
                             .add(new DocumentSummary.Field.Builder("otherteaser", "string").setHighlight(true).build())
                             .add(new DocumentSummary.Field("simple", "string"))
                             .build())
                .build();
        var two = new Schema.Builder("two").build();
        return new SchemaInfo(List.of(one, two), List.of());
    }

    public static JuniperSearcher createSearcher(SchemaInfo schemaInfo) {
        return new JuniperSearcher(new ComponentId("test"), new QrSearchersConfig(new QrSearchersConfig.Builder()), schemaInfo);
    }

    /**
     * Creates a search chain which always returns a result with one hit containing information given in this
     *
     * @param sdName the schema of the returned hit
     * @param content the content of the "dynteaser" field of the returned hit
     */
    public static Chain<Searcher> createSearchChain(String sdName, Object content) {
        DocumentSourceSearcher docsource = new DocumentSourceSearcher();
        addResult(new Query("?query=12"), sdName, content, docsource);
        addResult(new Query("?query=12&bolding=false"), sdName, content, docsource);
        return new Chain<>(createSearcher(createSchemaInfo()), docsource);
    }

    private static void addResult(Query query, String sdName, Object content, DocumentSourceSearcher docsource) {
        Result r = new Result(query);
        FastHit hit = new FastHit();
        hit.setId("http://abc.html");
        hit.setRelevance(new Relevance(1));
        hit.setField(Hit.SDDOCNAME_FIELD, sdName);
        hit.setField("dynteaser", content);
        r.hits().add(hit);
        docsource.addResult(query, r);
    }

    public static Execution createExecution(Chain<Searcher> chain) {
        return new Execution(chain, Execution.Context.createContextStub());
    }

    /** Returns the searched and filled result of a chain from {@link #createSearchChain}, for schema "one" with bolding */
    public static Result createResult(Object content) {
        return createResult("one", content, true);
    }

    /** Returns the searched and filled result of a chain from {@link #createSearchChain} */
    public static Result createResult(String sdName, Object content, boolean bolding) {
        Query query = new Query(bolding ? "?query=12" : "?query=12&bolding=false");
        Execution execution = createExecution(createSearchChain(sdName, content));
        Result result = execution.search(query);
        execution.fill(result);
        return result;
    }

}
