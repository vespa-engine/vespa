// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.querytransform;


import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.yahoo.prelude.IndexModel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import com.yahoo.prelude.SearchDefinition;
import com.yahoo.prelude.query.EquivItem;
import com.yahoo.prelude.query.NotItem;
import com.yahoo.prelude.query.SameElementItem;
import com.yahoo.prelude.query.StringInItem;
import org.junit.jupiter.api.Test;
import com.yahoo.component.chain.Chain;
import com.yahoo.prelude.Index;
import com.yahoo.prelude.IndexFacts;
import com.yahoo.prelude.query.AndItem;
import com.yahoo.prelude.query.OrItem;
import com.yahoo.prelude.query.PhraseItem;
import com.yahoo.prelude.query.PhraseSegmentItem;
import com.yahoo.prelude.query.WeightedSetItem;
import com.yahoo.prelude.query.WordAlternativesItem;
import com.yahoo.prelude.query.WordAlternativesItem.Alternative;
import com.yahoo.prelude.query.WordItem;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.search.Searcher;
import com.yahoo.search.searchchain.Execution;

/**
 * Tests term lowercasing in the search chain.
 *
 * @author Steinar Knutsen
 */
public class LowercasingTestCase {

    private static final String TEDDY = "teddy";
    private static final String BAMSE = "bamse";
    private static final String SARR = "sarr";

    private IndexFacts createIndexFacts() {
        SearchDefinition sd = new SearchDefinition("nalle");
        Index bamse = new Index(BAMSE);
        Index teddy = new Index(TEDDY);
        Index sarrBamse = new Index(SARR + "." + BAMSE);
        Index sarrTeddy = new Index(SARR + "." + TEDDY);
        Index defaultIndex = new Index("default");
        bamse.setLowercase(true);
        teddy.setLowercase(false);
        sarrBamse.setLowercase(true);
        sarrTeddy.setLowercase(true);
        defaultIndex.setLowercase(true);
        sd.addIndex(bamse);
        sd.addIndex(teddy);
        sd.addIndex(defaultIndex);
        sd.addIndex(sarrBamse);
        sd.addIndex(sarrTeddy);
        return new IndexFacts(new IndexModel(sd));
    }

    private Execution createExecution() {
        return new Execution(new Chain<Searcher>(
                new VespaLowercasingSearcher(new LowercasingConfig(new LowercasingConfig.Builder()))),
                Execution.Context.createContextStub(createIndexFacts()));
    }

    @Test
    void simple() {
        Query q = new Query();
        AndItem root = new AndItem();
        WordItem tmp;
        tmp = new WordItem("Gnuff", BAMSE, true);
        root.addItem(tmp);
        tmp = new WordItem("Blaff", TEDDY, true);
        root.addItem(tmp);
        tmp = new WordItem("Blyant", "", true);
        root.addItem(tmp);
        q.getModel().getQueryTree().setRoot(root);

        Result r = createExecution().search(q);
        root = (AndItem) r.getQuery().getModel().getQueryTree().getRoot();
        WordItem w0 = (WordItem) root.getItem(0);
        WordItem w1 = (WordItem) root.getItem(1);
        WordItem w2 = (WordItem) root.getItem(2);
        assertEquals("gnuff", w0.getWord());
        assertEquals("Blaff", w1.getWord());
        assertEquals("blyant", w2.getWord());
    }

    @Test
    void slightlyMoreComplexTree() {
        Query q = new Query();
        AndItem a0 = new AndItem();
        OrItem o0 = new OrItem();
        PhraseItem p0 = new PhraseItem();
        p0.setIndexName(BAMSE);
        PhraseSegmentItem p1 = new PhraseSegmentItem("Overbuljongterningpakkmesterassistent", true, false);
        p1.setIndexName(BAMSE);

        WordItem tmp;
        tmp = new WordItem("Nalle0", BAMSE, true);
        a0.addItem(tmp);

        tmp = new WordItem("Nalle1", BAMSE, true);
        o0.addItem(tmp);
        tmp = new WordItem("Nalle2", BAMSE, true);
        o0.addItem(tmp);
        a0.addItem(o0);

        tmp = new WordItem("Nalle3", BAMSE, true);
        p0.addItem(tmp);

        p1.addItem(new WordItem("Over", BAMSE, true));
        p1.addItem(new WordItem("buljong", BAMSE, true));
        p1.addItem(new WordItem("terning", BAMSE, true));
        p1.addItem(new WordItem("pakk", BAMSE, true));
        p1.addItem(new WordItem("Mester", BAMSE, true));
        p1.addItem(new WordItem("assistent", BAMSE, true));
        p1.lock();
        p0.addItem(p1);
        a0.addItem(p0);

        q.getModel().getQueryTree().setRoot(a0);

        Result r = createExecution().search(q);
        AndItem root = (AndItem) r.getQuery().getModel().getQueryTree().getRoot();
        tmp = (WordItem) root.getItem(0);
        assertEquals("nalle0", tmp.getWord());
        OrItem orElement = (OrItem) root.getItem(1);
        tmp = (WordItem) orElement.getItem(0);
        assertEquals("nalle1", tmp.getWord());
        tmp = (WordItem) orElement.getItem(1);
        assertEquals("nalle2", tmp.getWord());
        PhraseItem phrase = (PhraseItem) root.getItem(2);
        tmp = (WordItem) phrase.getItem(0);
        assertEquals("nalle3", tmp.getWord());
        PhraseSegmentItem locked = (PhraseSegmentItem) phrase.getItem(1);
        assertEquals("over", ((WordItem) locked.getItem(0)).getWord());
        assertEquals("buljong", ((WordItem) locked.getItem(1)).getWord());
        assertEquals("terning", ((WordItem) locked.getItem(2)).getWord());
        assertEquals("pakk", ((WordItem) locked.getItem(3)).getWord());
        assertEquals("mester", ((WordItem) locked.getItem(4)).getWord());
        assertEquals("assistent", ((WordItem) locked.getItem(5)).getWord());
    }

    @Test
    void testWeightedSet() {
        Query q = new Query();
        AndItem root = new AndItem();
        WeightedSetItem tmp;
        tmp = new WeightedSetItem(BAMSE);
        tmp.addToken("AbC", 3);
        root.addItem(tmp);
        tmp = new WeightedSetItem(TEDDY);
        tmp.addToken("dEf", 5);
        root.addItem(tmp);
        q.getModel().getQueryTree().setRoot(root);
        Result r = createExecution().search(q);
        root = (AndItem) r.getQuery().getModel().getQueryTree().getRoot();
        WeightedSetItem w0 = (WeightedSetItem) root.getItem(0);
        WeightedSetItem w1 = (WeightedSetItem) root.getItem(1);
        assertEquals(1, w0.getNumTokens());
        assertEquals(1, w1.getNumTokens());
        assertEquals("abc", w0.getTokens().next().getKey());
        assertEquals("dEf", w1.getTokens().next().getKey());
    }

    @Test
    void testDisableLowercasingWeightedSet() {
        Execution execution = new Execution(new Chain<Searcher>(
                        new VespaLowercasingSearcher(new LowercasingConfig(
                                new LowercasingConfig.Builder()
                                        .transform_weighted_sets(false)))),
                Execution.Context.createContextStub(createIndexFacts()));

        Query q = new Query();
        AndItem root = new AndItem();
        WeightedSetItem tmp;
        tmp = new WeightedSetItem(BAMSE);
        tmp.addToken("AbC", 3);
        root.addItem(tmp);
        tmp = new WeightedSetItem(TEDDY);
        tmp.addToken("dEf", 5);
        root.addItem(tmp);
        q.getModel().getQueryTree().setRoot(root);
        Result r = execution.search(q);
        root = (AndItem) r.getQuery().getModel().getQueryTree().getRoot();
        WeightedSetItem w0 = (WeightedSetItem) root.getItem(0);
        WeightedSetItem w1 = (WeightedSetItem) root.getItem(1);
        assertEquals(1, w0.getNumTokens());
        assertEquals(1, w1.getNumTokens());
        assertEquals("AbC", w0.getTokens().next().getKey());
        assertEquals("dEf", w1.getTokens().next().getKey());
    }

    @Test
    void testLowercasingWordAlternatives() {
        Execution execution = new Execution(new Chain<Searcher>(new VespaLowercasingSearcher(new LowercasingConfig(
                new LowercasingConfig.Builder().transform_weighted_sets(false)))), Execution.Context.createContextStub(createIndexFacts()));

        Query q = new Query();
        WordAlternativesItem root;
        List<WordAlternativesItem.Alternative> terms = new ArrayList<>();
        terms.add(new Alternative("ABC", 1.0));
        terms.add(new Alternative("def", 1.0));
        root = new WordAlternativesItem(BAMSE, true, null, terms);
        q.getModel().getQueryTree().setRoot(root);
        Result r = execution.search(q);
        root = (WordAlternativesItem) r.getQuery().getModel().getQueryTree().getRoot();
        assertEquals(3, root.getAlternatives().size());
        assertEquals("ABC", root.getAlternatives().get(0).word);
        assertEquals(1.0d, root.getAlternatives().get(0).exactness, 1e-15d);
        assertEquals("abc", root.getAlternatives().get(1).word);
        assertEquals(.7d, root.getAlternatives().get(1).exactness, 1e-15d);
        assertEquals("def", root.getAlternatives().get(2).word);
        assertEquals(1.0d, root.getAlternatives().get(2).exactness, 1e-15d);
    }

    @Test
    void testLowercasingSameElement() {
        Query q = new Query();
        SameElementItem root = new SameElementItem(SARR);
        root.addItem(new WordItem("ABC", BAMSE, true));
        root.addItem(new WordItem("DEF", TEDDY, true));
        q.getModel().getQueryTree().setRoot(root);
        Result r = createExecution().search(q);
        root = (SameElementItem) r.getQuery().getModel().getQueryTree().getRoot();
        WordItem w0 = (WordItem) root.getItem(0);
        WordItem w1 = (WordItem) root.getItem(1);
        assertEquals("abc", w0.getWord());
        assertEquals("def", w1.getWord());
    }

    /** Creates index facts where top-level "x" has lowercase=true but struct-field "myArray.x" has lowercase=false. */
    private Execution createCollisionExecution() {
        SearchDefinition sd = new SearchDefinition("test");
        Index topX = new Index("x");
        topX.setLowercase(true);
        sd.addIndex(topX);
        Index structX = new Index("myArray.x");
        structX.setLowercase(false);
        sd.addIndex(structX);
        return new Execution(new Chain<Searcher>(
                new VespaLowercasingSearcher(new LowercasingConfig(new LowercasingConfig.Builder()))),
                Execution.Context.createContextStub(new IndexFacts(new IndexModel(sd))));
    }

    @Test
    void testSameElementFieldNameCollision() {
        Query q = new Query();
        SameElementItem sameElement = new SameElementItem("myArray");
        sameElement.addItem(new WordItem("ABC", "x", true));
        q.getModel().getQueryTree().setRoot(sameElement);
        createCollisionExecution().search(q);

        SameElementItem result = (SameElementItem) q.getModel().getQueryTree().getRoot();
        WordItem w = (WordItem) result.getItem(0);
        assertEquals("ABC", w.getWord(), "struct-field myArray.x has lowercase=false, so should not be lowercased");
    }

    @Test
    void testTopLevelFieldLowercasedDespiteStructField() {
        Query q = new Query();
        AndItem and = new AndItem();
        and.addItem(new WordItem("ABC", "x", true));
        q.getModel().getQueryTree().setRoot(and);
        createCollisionExecution().search(q);

        AndItem result = (AndItem) q.getModel().getQueryTree().getRoot();
        WordItem w = (WordItem) result.getItem(0);
        assertEquals("abc", w.getWord(), "Top-level field x has lowercase=true, so should be lowercased");
    }

    @Test
    void testIn() {
        Query q = new Query();
        AndItem root = new AndItem();
        StringInItem tmp;
        tmp = new StringInItem(BAMSE);
        tmp.addToken("AbC");
        root.addItem(tmp);
        tmp = new StringInItem(TEDDY);
        tmp.addToken("dEf");
        root.addItem(tmp);
        q.getModel().getQueryTree().setRoot(root);
        Result r = createExecution().search(q);
        root = (AndItem) r.getQuery().getModel().getQueryTree().getRoot();
        StringInItem w0 = (StringInItem) root.getItem(0);
        StringInItem w1 = (StringInItem) root.getItem(1);
        assertEquals(1, w0.getTokens().size());
        assertEquals(1, w1.getTokens().size());
        assertEquals("abc", w0.getTokens().iterator().next());
        assertEquals("dEf", w1.getTokens().iterator().next());
    }

    @Test
    void testLowercasingNestedCompositesInSameElement() {
        Query q = new Query();
        SameElementItem root = new SameElementItem(SARR);

        // Use TEDDY: top-level teddy has lowercase=false, while sarr.teddy has lowercase=true.
        OrItem or = new OrItem();
        WordItem orW0 = new WordItem("XXL", TEDDY, true);
        WordItem orW1 = new WordItem("XL", TEDDY, true);
        or.addItem(orW0);
        or.addItem(orW1);
        root.addItem(or);

        NotItem not = new NotItem();
        WordItem posW = new WordItem("AVAILABLE", TEDDY, true);
        WordItem negW = new WordItem("SOLD_OUT", TEDDY, true);
        not.addPositiveItem(posW);
        not.addNegativeItem(negW);
        root.addItem(not);

        EquivItem equiv = new EquivItem();
        WordItem eqW0 = new WordItem("FOO", TEDDY, true);
        WordItem eqW1 = new WordItem("BAR", TEDDY, true);
        equiv.addItem(eqW0);
        equiv.addItem(eqW1);
        root.addItem(equiv);

        PhraseItem phrase = new PhraseItem(TEDDY);
        WordItem phW0 = new WordItem("HELLO", TEDDY, true);
        WordItem phW1 = new WordItem("WORLD", TEDDY, true);
        phrase.addItem(phW0);
        phrase.addItem(phW1);
        root.addItem(phrase);

        q.getModel().getQueryTree().setRoot(root);
        createExecution().search(q);

        assertEquals("xxl", orW0.getWord());
        assertEquals("xl", orW1.getWord());
        assertEquals("available", posW.getWord());
        assertEquals("sold_out", negW.getWord());
        assertEquals("foo", eqW0.getWord());
        assertEquals("bar", eqW1.getWord());
        assertEquals("hello", phW0.getWord());
        assertEquals("world", phW1.getWord());
    }

    @Test
    void testLowercasingInWeightedSetAndWordAlternativesInSameElement() {
        Query q = new Query();
        SameElementItem root = new SameElementItem(SARR);

        // Direct children using TEDDY (top-level lowercase=false, sarr.teddy lowercase=true)
        StringInItem directIn = new StringInItem(TEDDY);
        directIn.addToken("XXL");
        root.addItem(directIn);

        WeightedSetItem directWs = new WeightedSetItem(TEDDY);
        directWs.addToken("AbC", 3);
        root.addItem(directWs);

        WordAlternativesItem directAlt = new WordAlternativesItem(
                TEDDY, true, null, List.of(new Alternative("ABC", 1.0)));
        root.addItem(directAlt);

        // Nested inside OrItem
        OrItem or = new OrItem();
        StringInItem nestedIn = new StringInItem(TEDDY);
        nestedIn.addToken("XL");
        or.addItem(nestedIn);
        WeightedSetItem nestedWs = new WeightedSetItem(TEDDY);
        nestedWs.addToken("DeF", 2);
        or.addItem(nestedWs);
        WordAlternativesItem nestedAlt = new WordAlternativesItem(
                TEDDY, true, null, List.of(new Alternative("XYZ", 1.0)));
        or.addItem(nestedAlt);
        root.addItem(or);

        q.getModel().getQueryTree().setRoot(root);
        createExecution().search(q);

        assertEquals(List.of("xxl"), List.copyOf(directIn.getTokens()));
        assertEquals("abc", directWs.getTokens().next().getKey());
        assertEquals(List.of("ABC", "abc"), directAlt.getAlternatives().stream().map(a -> a.word).toList());

        assertEquals(List.of("xl"), List.copyOf(nestedIn.getTokens()));
        assertEquals("def", nestedWs.getTokens().next().getKey());
        assertEquals(List.of("XYZ", "xyz"), nestedAlt.getAlternatives().stream().map(a -> a.word).toList());
    }

    @Test
    void testLowercasingEmptyIndexInSameElement() {
        // BAMSE has lowercase=true
        Query q1 = new Query();
        SameElementItem lowerSameElement = new SameElementItem(BAMSE);
        WordItem directWord = new WordItem("ABC", "", true);
        lowerSameElement.addItem(directWord);
        OrItem or = new OrItem();
        WordItem nestedWord = new WordItem("DEF", "", true);
        StringInItem nestedIn = new StringInItem("");
        nestedIn.addToken("GHI");
        or.addItem(nestedWord);
        or.addItem(nestedIn);
        lowerSameElement.addItem(or);
        q1.getModel().getQueryTree().setRoot(lowerSameElement);
        createExecution().search(q1);

        assertEquals("abc", directWord.getWord());
        assertEquals("def", nestedWord.getWord());
        assertEquals(List.of("ghi"), List.copyOf(nestedIn.getTokens()));

        // TEDDY has lowercase=false
        Query q2 = new Query();
        SameElementItem casedSameElement = new SameElementItem(TEDDY);
        WordItem casedWord = new WordItem("ABC", "", true);
        casedSameElement.addItem(casedWord);
        q2.getModel().getQueryTree().setRoot(casedSameElement);
        createExecution().search(q2);

        assertEquals("ABC", casedWord.getWord());
    }

    @Test
    void testSameElementNestedFieldNameCollision() {
        Query q = new Query();
        SameElementItem sameElement = new SameElementItem("myArray");
        OrItem or = new OrItem();
        WordItem w = new WordItem("ABC", "x", true);
        StringInItem in = new StringInItem("x");
        in.addToken("DEF");
        WeightedSetItem ws = new WeightedSetItem("x");
        ws.addToken("GHI", 1);
        WordAlternativesItem alt = new WordAlternativesItem(
                "x", true, null, List.of(new Alternative("JKL", 1.0)));
        or.addItem(w);
        or.addItem(in);
        or.addItem(ws);
        or.addItem(alt);
        sameElement.addItem(or);
        q.getModel().getQueryTree().setRoot(sameElement);
        createCollisionExecution().search(q);

        assertEquals("ABC", w.getWord(), "struct-field myArray.x has lowercase=false");
        assertEquals(List.of("DEF"), List.copyOf(in.getTokens()), "struct-field myArray.x has lowercase=false");
        assertEquals("GHI", ws.getTokens().next().getKey(), "struct-field myArray.x has lowercase=false");
        assertEquals(List.of("JKL"), alt.getAlternatives().stream().map(a -> a.word).toList(),
                     "struct-field myArray.x has lowercase=false");
    }

}
