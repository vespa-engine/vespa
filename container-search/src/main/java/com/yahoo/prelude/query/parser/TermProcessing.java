// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.query.parser;

import com.yahoo.language.Language;

/**
 * Rules shared by the query parsers and searchers for which linguistics processing to apply to a query term.
 *
 * @author arnej
 */
public final class TermProcessing {

    private TermProcessing() {}

    /**
     * Returns whether a term can be segmented and stemmed, given the language and linguistics profile
     * that apply to it. Without a language this is only possible with a linguistics profile,
     * which can be defined without a language.
     *
     * @param language the language of the term, which may be {@link Language#UNKNOWN}
     * @param profile the linguistics profile applying to the term, or null if none
     */
    public static boolean canSegmentAndStem(Language language, String profile) {
        return language != Language.UNKNOWN || profile != null;
    }

}
