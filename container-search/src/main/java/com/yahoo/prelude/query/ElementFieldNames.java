// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.query;

/**
 * Resolves the full field name searched by an item, which is inside an ancestor field
 * if the item is a descendant of a sameElement or mapMatch.
 *
 * @author arnej
 */
class ElementFieldNames {

    private ElementFieldNames() { }

    /**
     * Returns the given index name, prefixed by the field name of the enclosing sameElement or mapMatch
     * and a dot if this item is inside one. If the index name is empty (referring to the element value
     * itself), returns the enclosing field name without a dot.
     */
    static String fieldName(CompositeItem parent, String indexName) {
        for (CompositeItem ancestor = parent; ancestor != null; ancestor = ancestor.getParent()) {
            if (ancestor instanceof SameElementItem sameElement)
                return join(sameElement.getFieldName(), indexName);
            if (ancestor instanceof MapMatchItem mapMatch)
                return join(mapMatch.getFieldName(), indexName);
        }
        return indexName;
    }

    private static String join(String parentField, String indexName) {
        return (indexName == null || indexName.isEmpty()) ? parentField : parentField + "." + indexName;
    }

}
