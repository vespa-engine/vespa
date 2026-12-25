// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.query;

/**
 * The expected number of documents matching an item given a corpus of
 * multiple documents. This is the raw data used to calculate variants
 * of idf, used as significance.
 *
 * @param frequency the number of documents in which an item occurs
 * @param count     the total number of documents in the corpus
 */
public record DocumentFrequency(long frequency, long count) {

    @Override
    public String toString() {
        return "{frequency: " + frequency + ", count: " + count + "}";
    }

    public static DocumentFrequency from(com.yahoo.language.significance.DocumentFrequency significanceDocumentFrequency) {
        return new DocumentFrequency(significanceDocumentFrequency.frequency(),
                                     significanceDocumentFrequency.corpusSize());
    }

}
