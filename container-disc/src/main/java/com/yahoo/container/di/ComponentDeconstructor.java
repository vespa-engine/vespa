// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.container.di;

import org.osgi.framework.Bundle;

import java.time.Duration;
import java.util.Collection;
import java.util.List;

/**
 * @author gjoranv
 * @author Tony Vaagenes
 */
public interface ComponentDeconstructor {

    /** Deconstructs the given components in order, then the given bundles. */
    void deconstruct(long generation, List<Object> components, Collection<Bundle> bundles);

    /**
     * Waits until all deconstruction tasks submitted before this call have completed.
     *
     * @return true if all tasks completed within the given timeout, false otherwise
     */
    default boolean awaitPendingDeconstructions(Duration timeout) { return true; }

    /** Wait for all previous destruction tasks to complete */
    default void shutdown() {}

}
