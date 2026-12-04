// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

package com.yahoo.prelude.query;

import ai.vespa.searchlib.searchprotocol.protobuf.SearchProtocol;
import com.yahoo.prelude.query.textualrepresentation.Discloser;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Represents a query item matching the documents whose sparse tensor field has at least one
 * of the given labels, like {@link DotProductItem} does for the tokens of a weighted set.
 * The raw score is the dot product between the document tensor and the labels with their weights.
 * Unlike DotProductItem, the weights are floating-point numbers.
 * The field name (AKA the index name) given must be a tensor attribute with exactly one mapped dimension.
 *
 * @author arnej
 */
public class SparseTensorDotProductItem extends SimpleTaggableItem {

    private String field;
    private LinkedHashMap<String, Double> labels = new LinkedHashMap<>();

    public SparseTensorDotProductItem(String fieldName) {
        this.field = Objects.requireNonNull(fieldName);
    }

    /** Returns the name of the index (field) to be searched */
    public String getIndexName() { return field; }

    @Override
    public void setIndexName(String index) { this.field = index; }

    /**
     * Adds a label with the given weight, replacing the weight if the label was already added.
     *
     * @throws IllegalArgumentException if the weight is NaN or infinite
     */
    public void addLabel(String label, double weight) {
        if ( ! Double.isFinite(weight))
            throw new IllegalArgumentException("The weight of label '" + label + "' must be a finite number, but was " + weight);
        labels.put(Objects.requireNonNull(label), weight);
    }

    /** Returns the weight of the given label, or null if it is not present. */
    public Double getLabelWeight(String label) { return labels.get(label); }

    /** Returns an unmodifiable view of the labels and their weights, in insertion order. */
    public Map<String, Double> getLabels() { return Collections.unmodifiableMap(labels); }

    /** Returns the number of labels */
    public int getNumLabels() { return labels.size(); }

    @Override
    public ItemType getItemType() { return ItemType.SPARSE_TENSOR_DOT_PRODUCT; }

    @Override
    public String getName() { return "SPARSE_TENSOR_DOT_PRODUCT"; }

    @Override
    public int getTermCount() { return 1; }

    @Override
    public int encode(ByteBuffer buffer, SerializationContext context) {
        throw new UnsupportedOperationException(getName() + " can only be serialized as protobuf");
    }

    @Override
    protected void appendBodyString(StringBuilder buffer) {
        buffer.append("{field=").append(field);
        buffer.append(",labels=").append(labels);
        buffer.append("}");
    }

    @Override
    public void disclose(Discloser discloser) {
        super.disclose(discloser);
        discloser.addProperty("field", field);
        discloser.addProperty("labels", labels);
    }

    @Override
    @SuppressWarnings("unchecked")
    public SparseTensorDotProductItem clone() {
        var clone = (SparseTensorDotProductItem)super.clone();
        clone.labels = (LinkedHashMap<String, Double>)this.labels.clone();
        return clone;
    }

    @Override
    public boolean equals(Object o) {
        if (o == this) return true;
        if ( ! super.equals(o)) return false;
        var other = (SparseTensorDotProductItem)o;
        if ( ! this.field.equals(other.field)) return false;
        if ( ! this.labels.equals(other.labels)) return false;
        return true;
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), field, labels);
    }

    @Override
    SearchProtocol.QueryTreeItem toProtobuf(SerializationContext context) {
        var builder = SearchProtocol.ItemSparseTensorDotProduct.newBuilder();
        builder.setProperties(ToProtobuf.buildTermProperties(this, getIndexName()));
        for (var entry : labels.entrySet()) {
            builder.addWeightedLabels(SearchProtocol.DoubleWeightedString.newBuilder()
                                                                         .setValue(entry.getKey())
                                                                         .setWeight(entry.getValue())
                                                                         .build());
        }
        return SearchProtocol.QueryTreeItem.newBuilder()
                .setItemSparseTensorDotProduct(builder.build())
                .build();
    }

}
