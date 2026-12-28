// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.feed.client;

import java.util.Optional;

/**
 * Result for a document operation which completed normally.
 *
 * @author bjorncs
 * @author jonmv
 */
public interface Result {

    enum Type {
        success,
        conditionNotMet
    }

    Type type();
    DocumentId documentId();
    Optional<String> resultMessage();
    Optional<String> traceMessage();

    /**
     * Returns whether the operation was successfully processed, but ignored by Vespa because the document
     * did not match the document selection of any content cluster. The result type is {@link Type#success} in this case.
     */
    default boolean ignored() { return false; }

}
