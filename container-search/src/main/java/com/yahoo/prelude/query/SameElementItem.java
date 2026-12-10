// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.query;

import ai.vespa.searchlib.searchprotocol.protobuf.SearchProtocol;
import com.yahoo.protect.Validator;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A query item where all terms are required to match in the same value of a multi-value field.
 *
 * @author baldersheim
 */
public class SameElementItem extends NonReducibleCompositeItem implements HasIndexItem {

    private String fieldName;
    private List<Integer> elementFilter = new ArrayList<>();

    public SameElementItem(String fieldName) {
        Validator.ensureNonEmpty("Field name", fieldName);
        this.fieldName = fieldName;
    }

    @Override
    protected void encodeThis(ByteBuffer buffer, SerializationContext context) {
        // The binary query stack format has no element filter field, and silently dropping the
        // filter would over-match, so refuse rather than produce a query with different semantics.
        if ( ! elementFilter.isEmpty()) {
            throw new IllegalStateException("cannot serialize sameElement with an element filter in old protocol");
        }
        super.encodeThis(buffer, context);
        putString(fieldName, buffer);
    }

    @Override
    protected void appendHeadingString(StringBuilder buffer) { }

    @Override
    protected void appendBodyString(StringBuilder buffer) {
        buffer.append(fieldName);
        if ( ! elementFilter.isEmpty()) {
            buffer.append('[');
            for (var element : elementFilter) {
                buffer.append(element);
                buffer.append(", ");
            }
            buffer.setLength(buffer.length() - ", ".length());
            buffer.append(']');
        }
        buffer.append(':');
        buffer.append('{');
        super.appendBodyString(buffer);
        buffer.append('}');
    }

    @Override
    public ItemType getItemType() {
        return ItemType.SAME_ELEMENT;
    }

    @Override
    public String getName() {
        return getItemType().toString();
    }

    public String getFieldName() { return fieldName; }

    @Override
    public void setIndexName(String index) {
        fieldName = index;
    }

    @Override
    public String getIndexName() {
        return fieldName;
    }

    /**
     * Returns the element filter. If set, only the element ids in the element filter is required to match.
     */
    public List<Integer> getElementFilter() {
        return elementFilter;
    }

    /**
     * Set an element filter. The filter cannot contain null values or negative numbers.
     * The filter will be deduplicated and sorted.
     */
    public void setElementFilter(List<Integer> filter) {
        if (filter == null)
            filter = new ArrayList<>();
        elementFilter = filter.stream().distinct().sorted().toList();
    }

    @Override
    public int getNumWords() {
        return getItemCount();
    }

    /**
     * Returns the unique id of this item. A sameElement item is not a {@link TaggableItem}, as the terms inside it
     * are tagged too, and tagging stops at taggable items. It is given a unique id when it has a label, so the
     * label reaches the backend ranking framework, which ranks the sameElement as a term of its own.
     */
    public int getUniqueID() {
        return uniqueID;
    }

    /** Sets the unique id of this item. See {@link #getUniqueID}. */
    public void setUniqueID(int id) {
        setHasUniqueID(true);
        uniqueID = id;
    }

    @Override
    public boolean equals(Object other) {
        if ( ! super.equals(other)) return false;
        return Objects.equals(this.fieldName, ((SameElementItem)other).fieldName)
               && Objects.equals(this.elementFilter, ((SameElementItem)other).elementFilter);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), fieldName, elementFilter);
    }

    @Override
    SearchProtocol.QueryTreeItem toProtobuf(SerializationContext context) {
        var builder = SearchProtocol.ItemSameElement.newBuilder();
        builder.setProperties(ToProtobuf.buildTermProperties(this, fieldName));
        for (var filter : elementFilter) {
            builder.addElementFilter(filter);
        }
        for (var child : items()) {
            builder.addChildren(child.toProtobuf(context));
        }
        return SearchProtocol.QueryTreeItem.newBuilder()
                .setItemSameElement(builder.build())
                .build();
    }

}
