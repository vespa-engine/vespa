// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.language.significance;

/**
 * @author Marius Arhaug
 */
public interface SignificanceModel {

    /** Returns the id of this model. */
    String getId();

    /**
     * Returns the document frequency of the given word along with the size of the document corpus,
     * or frequency 1 (never null) if it is not present in this model.
     */
    DocumentFrequency documentFrequency(String word);

}
