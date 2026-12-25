// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.language.significance;

/**
 * A document frequency to use for TF/IDF calculations.
 *
 * @param frequency the *count* of documents containing this word (not strictly the frequency)
 * @param corpusSize the total number of documents in the corpus
 * @author Marius Arhaug
 */
public record DocumentFrequency(long frequency, long corpusSize) {
}
