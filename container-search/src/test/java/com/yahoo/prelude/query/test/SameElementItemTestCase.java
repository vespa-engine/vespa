// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.query.test;

import com.yahoo.prelude.query.AndItem;
import com.yahoo.prelude.query.AndSegmentItem;
import com.yahoo.prelude.query.EquivItem;
import com.yahoo.prelude.query.NotItem;
import com.yahoo.prelude.query.OrItem;
import com.yahoo.prelude.query.PhraseItem;
import com.yahoo.prelude.query.PhraseSegmentItem;
import com.yahoo.prelude.query.SameElementItem;
import com.yahoo.prelude.query.SerializationContext;
import com.yahoo.prelude.query.StringInItem;
import com.yahoo.prelude.query.WeightedSetItem;
import com.yahoo.prelude.query.WordItem;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.fail;

public class SameElementItemTestCase {

    @Test
    void testAddItem() {
        SameElementItem s = new SameElementItem("structa");
        s.addItem(new WordItem("b", "f1"));
        s.addItem(new WordItem("c", "f2"));
        s.addItem(new WordItem("d", "f3"));
        assertEquals("structa:{f1:b f2:c f3:d}", s.toString());
    }

    @Test
    void testEqualsConsidersElementFilter() {
        SameElementItem a = new SameElementItem("structa");
        a.addItem(new WordItem("b", "f1"));
        SameElementItem b = new SameElementItem("structa");
        b.addItem(new WordItem("b", "f1"));
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());

        b.setElementFilter(List.of(1));
        assertNotEquals(a, b);

        a.setElementFilter(List.of(1));
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());

        b.setElementFilter(List.of(2));
        assertNotEquals(a, b);
    }

    @Test
    void testBinaryEncodingRejectsElementFilter() {
        SameElementItem plain = new SameElementItem("structa");
        plain.addItem(new WordItem("b", "f1"));
        plain.encode(java.nio.ByteBuffer.allocate(1024), SerializationContext.ignored());

        SameElementItem filtered = new SameElementItem("structa");
        filtered.addItem(new WordItem("b", "f1"));
        filtered.setElementFilter(List.of(1));
        try {
            filtered.encode(java.nio.ByteBuffer.allocate(1024), SerializationContext.ignored());
            fail("expected encode to reject an element filter");
        } catch (IllegalStateException expected) {
            // The binary query stack cannot represent the filter; dropping it would over-match.
        }
    }

    @Test
    void testClone() {
        SameElementItem s = new SameElementItem("structa");
        s.addItem(new WordItem("b", "f1"));
        s.addItem(new WordItem("c", "f2"));
        s.addItem(new WordItem("d", "f3"));
        assertEquals("structa:{f1:b f2:c f3:d}", s.toString());
        SameElementItem c = (SameElementItem) s.clone();
        assertEquals("structa:{f1:b f2:c f3:d}", c.toString());
    }

    @Test
    void requireAllowCommonPrefix() {
        SameElementItem s = new SameElementItem("structa");
        s.addItem(new WordItem("b", "f1"));
        s.addItem(new WordItem("c", "structaf2"));
        assertEquals("structa:{f1:b structaf2:c}", s.toString());
    }

    @Test
    void requireChildrenCanHavePrefixCommonWithParent() {
        SameElementItem s = new SameElementItem("structa");
        s.addItem(new WordItem("b", "f1"));
        s.addItem(new WordItem("c", "structa.f2"));
        assertEquals("structa:{f1:b structa.f2:c}", s.toString());
    }

    @Test
    void testGetFieldName() {
        SameElementItem parent = new SameElementItem("myArray");
        WordItem word = new WordItem("value", "x");
        parent.addItem(word);
        assertEquals("x", word.getIndexName());
        assertEquals("myArray.x", word.getFieldName());
    }

    @Test
    void testGetFieldNameOutsideSameElement() {
        WordItem word = new WordItem("value", "x");
        assertEquals("x", word.getIndexName());
        assertEquals("x", word.getFieldName(), "Outside SameElement, getFieldName returns getIndexName");

        AndItem and = new AndItem();
        and.addItem(word);
        assertEquals("x", word.getFieldName(), "Inside non-SameElement parent, getFieldName returns getIndexName");
    }

    @Test
    void testGetFieldNameForCompositeIndexedItem() {
        SameElementItem parent = new SameElementItem("myArray");
        PhraseItem phrase = new PhraseItem();
        phrase.setIndexName("x");
        phrase.addItem(new WordItem("a"));
        parent.addItem(phrase);
        assertEquals("x", phrase.getIndexName());
        assertEquals("myArray.x", phrase.getFieldName());
    }

    @Test
    void testGetFieldNameForIndexedSegmentItem() {
        SameElementItem parent = new SameElementItem("myArray");
        PhraseSegmentItem segment = new PhraseSegmentItem("a b", true, false);
        segment.setIndexName("x");
        segment.addItem(new WordItem("a"));
        segment.addItem(new WordItem("b"));
        segment.lock();
        parent.addItem(segment);
        assertEquals("x", segment.getIndexName());
        assertEquals("myArray.x", segment.getFieldName());
    }

    @Test
    void testGetFieldNameForAndSegmentItem() {
        SameElementItem parent = new SameElementItem("myArray");
        AndSegmentItem segment = new AndSegmentItem("a b", true, false);
        segment.addItem(new WordItem("a", "x", true));
        segment.addItem(new WordItem("b", "x", true));
        parent.addItem(segment);
        assertEquals("x", segment.getIndexName());
        assertEquals("myArray.x", segment.getFieldName());
    }

    @Test
    void testGetFieldNameNestedInComposite() {
        SameElementItem parent = new SameElementItem("myArray");

        OrItem or = new OrItem();
        WordItem orWord = new WordItem("a", "x");
        or.addItem(orWord);
        parent.addItem(or);

        NotItem not = new NotItem();
        WordItem posWord = new WordItem("b", "x");
        WordItem negWord = new WordItem("c", "y");
        not.addPositiveItem(posWord);
        not.addNegativeItem(negWord);
        parent.addItem(not);

        EquivItem equiv = new EquivItem();
        WordItem equivWord = new WordItem("d", "x");
        equiv.addItem(equivWord);
        parent.addItem(equiv);

        PhraseItem phrase = new PhraseItem("x");
        WordItem phraseWord = new WordItem("e", "x");
        phrase.addItem(phraseWord);
        parent.addItem(phrase);

        assertEquals("myArray.x", orWord.getFieldName());
        assertEquals("myArray.x", posWord.getFieldName());
        assertEquals("myArray.y", negWord.getFieldName());
        assertEquals("myArray.x", equivWord.getFieldName());
        assertEquals("myArray.x", phraseWord.getFieldName());
    }

    @Test
    void testGetFieldNameForInAndWeightedSet() {
        StringInItem inOutside = new StringInItem("x");
        WeightedSetItem wsOutside = new WeightedSetItem("x");
        assertEquals("x", inOutside.getFieldName());
        assertEquals("x", wsOutside.getFieldName());

        SameElementItem parent = new SameElementItem("myArray");
        StringInItem directIn = new StringInItem("x");
        parent.addItem(directIn);

        OrItem or = new OrItem();
        StringInItem nestedIn = new StringInItem("y");
        WeightedSetItem nestedWs = new WeightedSetItem("z");
        or.addItem(nestedIn);
        or.addItem(nestedWs);
        parent.addItem(or);

        assertEquals("myArray.x", directIn.getFieldName());
        assertEquals("myArray.y", nestedIn.getFieldName());
        assertEquals("myArray.z", nestedWs.getFieldName());
    }

    @Test
    void testGetFieldNameWithEmptyIndexName() {
        SameElementItem parent = new SameElementItem("myArray");
        WordItem directWord = new WordItem("a", "");
        parent.addItem(directWord);

        OrItem or = new OrItem();
        WordItem nestedWord = new WordItem("b", "");
        StringInItem nestedIn = new StringInItem("");
        or.addItem(nestedWord);
        or.addItem(nestedIn);
        parent.addItem(or);

        assertEquals("myArray", directWord.getFieldName());
        assertEquals("myArray", nestedWord.getFieldName());
        assertEquals("myArray", nestedIn.getFieldName());
    }

    @Test
    void requireAllChildrenHaveNonEmptyTerm() {
        try {
            SameElementItem s = new SameElementItem("structa");
            s.addItem(new WordItem("", "f2"));
            fail("Expected exception");
        }
        catch (IllegalArgumentException e) { // Success
            assertEquals("The word of a word item cannot be empty", e.getMessage());
        }
    }

}
