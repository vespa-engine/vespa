// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.jdisc.http.server.jetty;

import com.google.inject.Module;
import com.yahoo.jdisc.Metric;
import com.yahoo.jdisc.application.MetricConsumer;

import java.util.Map;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author bjorncs
 */
class MetricConsumerMock {

    static final Metric.Context STATIC_CONTEXT = new Metric.Context() {};

    private final MetricConsumer mockitoMock = mock(MetricConsumer.class);

    /** Context carrying the dimensions it was created with. Only used by {@link #withDimensionContexts()}. */
    record DimensionContext(Map<String, ?> dimensions) implements Metric.Context {}

    /** All contexts are {@link #STATIC_CONTEXT}, regardless of dimensions */
    MetricConsumerMock() { this(false); }

    private MetricConsumerMock(boolean dimensionContexts) {
        if (dimensionContexts) {
            when(mockitoMock.createContext(anyMap()))
                    .thenAnswer(invocation -> new DimensionContext(Map.copyOf(invocation.<Map<String, ?>>getArgument(0))));
        } else {
            when(mockitoMock.createContext(anyMap())).thenReturn(STATIC_CONTEXT);
        }
    }

    /** Returns a mock where each context is a {@link DimensionContext}, allowing tests to verify dimensions */
    static MetricConsumerMock withDimensionContexts() { return new MetricConsumerMock(true); }

    MetricConsumer mockitoMock() { return mockitoMock; }
    Module asGuiceModule() { return binder -> binder.bind(MetricConsumer.class).toInstance(mockitoMock); }

}
