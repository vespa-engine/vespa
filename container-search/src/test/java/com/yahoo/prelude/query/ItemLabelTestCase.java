// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.query;

import java.lang.reflect.Modifier;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import ai.vespa.searchlib.searchprotocol.protobuf.SearchProtocol;
import com.yahoo.search.Query;
import com.yahoo.search.query.parser.Parsable;
import com.yahoo.search.query.parser.ParserEnvironment;
import com.yahoo.search.yql.YqlParser;
import com.yahoo.prelude.query.textualrepresentation.Discloser;

public class ItemLabelTestCase {

    private static final class LabelCatcher implements Discloser {
        public String label = null;
        public void addProperty(String key, Object value) {
            if (key.equals("label")) {
                if (value == null) {
                    label = "null";
                } else {
                    label = (String) value;
                }
            }
        }
        public void setValue(Object value) {}
        public void addChild(Item item) {}
    }

    @Test
    final void testLabelVisibility() throws Exception {
        assertTrue(Modifier.isPublic(Item.class.getMethod("setLabel", String.class).getModifiers()));
        assertTrue(Modifier.isPublic(Item.class.getMethod("getLabel").getModifiers()));
    }

    @Test
    final void testLabelAccess() {
        Item item = new WordItem("word");
        assertFalse(item.hasUniqueID());
        assertNull(item.getLabel());
        item.setLabel("my_label");
        assertTrue(item.hasUniqueID());
        assertEquals("my_label", item.getLabel());
    }

    @Test
    final void testLabelDisclose() {
        LabelCatcher catcher = new LabelCatcher();
        Item item = new WordItem("word");
        item.disclose(catcher);
        assertNull(catcher.label);
        item.setLabel("my_other_label");
        item.disclose(catcher);
        assertEquals("my_other_label", item.getLabel());
    }

    @Test
    final void testLabelEncode() {
        Item w1 = new WordItem("w1");
        Item w2 = new WordItem("w2");
        Item w3 = new WordItem("w3");
        AndItem and = new AndItem();
        Query query = new Query();

        w1.setLabel("bar");
        w3.setLabel("foo");
        and.addItem(w1);
        and.addItem(w2);
        and.addItem(w3);
        and.setLabel("missing");
        query.getModel().getQueryTree().setRoot(and);
        query.prepare();
        assertEquals("3", query.getRanking().getProperties().get("vespa.label.foo.id").get(0));
        assertEquals("1", query.getRanking().getProperties().get("vespa.label.bar.id").get(0));

        // Conceptually, any node can have a label. However, only
        // taggable nodes are allowed to have a unique id. Taggable
        // nodes act as leaf nodes, but labels should be possible for
        // any combination of nodes in the query tree. Thus, generic
        // labeling is appropriate, but only those items that are also
        // taggable will propagate their labels to the bank-end. We
        // can live with this weakness for now, as the nodes we
        // typically need to label in the back-end are leaf-ish nodes.
        assertNull(query.getRanking().getProperties().get("vespa.label.missing.id"));
    }

    @Test
    final void testLabelWrapperIsTaggedButNotTreatedAsALeaf() {
        WordItem w1 = new WordItem("w1");
        WordItem w2 = new WordItem("w2");
        LabelWrapperItem wrapper = new LabelWrapperItem("my_label", 2.5);
        AndItem and = new AndItem();
        Query query = new Query();

        w2.setLabel("below_wrapper");
        wrapper.addItem(w2);
        and.addItem(w1);
        and.addItem(wrapper);
        query.getModel().getQueryTree().setRoot(and);
        query.prepare();

        // The wrapper itself is taggable, so its label reaches the back-end
        assertTrue(wrapper.getUniqueID() > 0);
        assertEquals(String.valueOf(wrapper.getUniqueID()),
                     query.getRanking().getProperties().get("vespa.label.my_label.id").get(0));

        // ... and unlike other taggable items it is descended into, so its child is tagged as well
        assertTrue(w2.getUniqueID() > 0);
        assertEquals(String.valueOf(w2.getUniqueID()),
                     query.getRanking().getProperties().get("vespa.label.below_wrapper.id").get(0));
    }

    @Test
    final void testSameElementLabelReachesRankProperties() {
        WordItem w1 = new WordItem("w1", "title");
        WordItem name = new WordItem("john", "name");
        name.setLabel("name_label");
        IntItem year = new IntItem("1990", "year");
        SameElementItem sameElement = new SameElementItem("persons");
        sameElement.addItem(name);
        sameElement.addItem(year);
        sameElement.setLabel("se");
        AndItem and = new AndItem();
        and.addItem(w1);
        and.addItem(sameElement);
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(and);
        query.prepare();

        // The labeled sameElement gets a unique id in tree order ...
        assertEquals(1, w1.getUniqueID());
        assertEquals(2, sameElement.getUniqueID());
        assertEquals("2", query.getRanking().getProperties().get("vespa.label.se.id").get(0));
        // ... and its children are still tagged as separate terms
        assertEquals(3, name.getUniqueID());
        assertEquals(4, year.getUniqueID());
        assertEquals("3", query.getRanking().getProperties().get("vespa.label.name_label.id").get(0));
    }

    @Test
    final void testUnlabeledSameElementHasNoUniqueId() {
        SameElementItem sameElement = new SameElementItem("persons");
        sameElement.addItem(new WordItem("john", "name"));
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(sameElement);
        query.prepare();
        assertFalse(sameElement.hasUniqueID());
    }

    @Test
    final void testSameElementIdsFollowTreeOrder() {
        // a AND sameElement(b, c) AND d: a gets 1, the sameElement 2, b and c 3 and 4, and d 5
        WordItem a = new WordItem("a", "title");
        WordItem b = new WordItem("b", "name");
        WordItem c = new WordItem("c", "role");
        WordItem d = new WordItem("d", "title");
        SameElementItem sameElement = new SameElementItem("persons");
        sameElement.addItem(b);
        sameElement.addItem(c);
        sameElement.setLabel("se");
        AndItem and = new AndItem();
        and.addItem(a);
        and.addItem(sameElement);
        and.addItem(d);
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(and);
        query.prepare();

        assertEquals(1, a.getUniqueID());
        assertEquals(2, sameElement.getUniqueID());
        assertEquals(3, b.getUniqueID());
        assertEquals(4, c.getUniqueID());
        assertEquals(5, d.getUniqueID());
        assertEquals(List.of("2"), query.getRanking().getProperties().get("vespa.label.se.id"));
    }

    @Test
    final void testSeveralSameElementsGetIdsInTreeOrder() {
        WordItem a = new WordItem("a", "name");
        WordItem b = new WordItem("b", "name");
        WordItem c = new WordItem("c", "name");
        SameElementItem first = sameElement("persons", "first", a);
        SameElementItem unlabeled = sameElement("persons", null, b);
        SameElementItem second = sameElement("persons", "second", c);
        OrItem or = new OrItem();
        or.addItem(first);
        or.addItem(unlabeled);
        or.addItem(second);
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(or);
        query.prepare();

        // Only the labeled sameElement items get ids, in tree order with the terms
        assertEquals(1, first.getUniqueID());
        assertEquals(2, a.getUniqueID());
        assertFalse(unlabeled.hasUniqueID());
        assertEquals(3, b.getUniqueID());
        assertEquals(4, second.getUniqueID());
        assertEquals(5, c.getUniqueID());
        assertEquals(List.of("1"), query.getRanking().getProperties().get("vespa.label.first.id"));
        assertEquals(List.of("4"), query.getRanking().getProperties().get("vespa.label.second.id"));
    }

    @Test
    final void testSameElementSharingLabelWithItsChild() {
        WordItem name = new WordItem("john", "name");
        name.setLabel("shared");
        SameElementItem sameElement = sameElement("persons", "shared", name);
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(sameElement);
        query.prepare();

        assertEquals(1, sameElement.getUniqueID());
        assertEquals(2, name.getUniqueID());
        assertEquals(List.of("1", "2"), query.getRanking().getProperties().get("vespa.label.shared.id"));
    }

    @Test
    final void testLabeledSameElementInsideLabelWrapper() {
        WordItem name = new WordItem("john", "name");
        SameElementItem sameElement = sameElement("persons", "se", name);
        LabelWrapperItem wrapper = new LabelWrapperItem("wrapper", 1.5);
        wrapper.addItem(sameElement);
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(wrapper);
        query.prepare();

        assertEquals(1, wrapper.getUniqueID());
        assertEquals(2, sameElement.getUniqueID());
        assertEquals(3, name.getUniqueID());
        assertEquals(List.of("1"), query.getRanking().getProperties().get("vespa.label.wrapper.id"));
        assertEquals(List.of("2"), query.getRanking().getProperties().get("vespa.label.se.id"));
    }

    @Test
    final void testSameElementLabelFromYqlReachesBackend() {
        String yql = "select * from sources * where title contains \"a\" and " +
                     "persons contains ({label: \"se\"} sameElement(name contains \"john\"))";
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(
                new YqlParser(new ParserEnvironment()).parse(new Parsable().setQuery(yql)).getRoot());
        query.prepare();

        AndItem and = (AndItem) query.getModel().getQueryTree().getRoot();
        SameElementItem sameElement = (SameElementItem) and.getItem(1);
        assertEquals(2, sameElement.getUniqueID());
        assertEquals(List.of("2"), query.getRanking().getProperties().get("vespa.label.se.id"));

        SearchProtocol.QueryTreeItem proto = ToProtobuf.convertFromQuery(sameElement, new SerializationContext(1.0));
        assertEquals(2, proto.getItemSameElement().getProperties().getUniqueId());
        assertEquals("persons", proto.getItemSameElement().getProperties().getIndex());
    }

    private static SameElementItem sameElement(String field, String label, Item child) {
        SameElementItem sameElement = new SameElementItem(field);
        sameElement.addItem(child);
        if (label != null) sameElement.setLabel(label);
        return sameElement;
    }

    @Test
    final void testInLabelReachesRankProperties() {
        StringInItem tags = new StringInItem("tags");
        tags.addToken("red");
        tags.addToken("blue");
        tags.setLabel("color");

        NumericInItem year = new NumericInItem("year");
        year.addToken(2020L);
        year.addToken(2021L);
        year.setLabel("yr");

        OrItem or = new OrItem();
        or.addItem(tags);
        or.addItem(year);
        Query query = new Query();
        query.getModel().getQueryTree().setRoot(or);
        query.prepare();

        assertTrue(tags.getUniqueID() > 0);
        assertTrue(year.getUniqueID() > 0);
        assertEquals(String.valueOf(tags.getUniqueID()),
                     query.getRanking().getProperties().get("vespa.label.color.id").get(0));
        assertEquals(String.valueOf(year.getUniqueID()),
                     query.getRanking().getProperties().get("vespa.label.yr.id").get(0));
    }

    @Test
    final void testSharedLabelEncodesAllUniqueIds() {
        WordItem w1 = new WordItem("w1");
        WordItem w2 = new WordItem("w2");
        AndItem and = new AndItem();
        Query query = new Query();

        w1.setLabel("shared");
        w2.setLabel("shared");
        and.addItem(w1);
        and.addItem(w2);
        query.getModel().getQueryTree().setRoot(and);
        query.prepare();
        var values = query.getRanking().getProperties().get("vespa.label.shared.id");
        assertEquals(2, values.size());
        assertEquals(String.valueOf(w1.getUniqueID()), values.get(0));
        assertEquals(String.valueOf(w2.getUniqueID()), values.get(1));
    }

}
