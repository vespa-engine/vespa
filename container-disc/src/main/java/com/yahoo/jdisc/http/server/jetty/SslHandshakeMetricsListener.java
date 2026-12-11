// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.jdisc.http.server.jetty;

import com.yahoo.jdisc.Metric;
import com.yahoo.security.tls.TlsContext;
import org.eclipse.jetty.io.ssl.SslHandshakeListener;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSession;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A {@link SslHandshakeListener} that reports metrics for SSL handshake failures and successes.
 *
 * @author bjorncs
 */
class SslHandshakeMetricsListener implements SslHandshakeListener {

    private final static Logger log = Logger.getLogger(SslHandshakeMetricsListener.class.getName());

    /** Dimension value used for anything outside the known set, to keep the number of time series bounded */
    static final String OTHER = "other";

    private final Metric metric;
    private final String connectorName;
    private final int listenPort;

    SslHandshakeMetricsListener(Metric metric, String connectorName, int listenPort) {
        this.metric = metric;
        this.connectorName = connectorName;
        this.listenPort = listenPort;
    }

    @Override
    public void handshakeFailed(Event event, Throwable throwable) {
        log.log(Level.FINE, throwable, () -> "Ssl handshake failed: " + throwable.getMessage());
        String metricName = SslHandshakeFailure.fromSslHandshakeException((SSLHandshakeException) throwable)
                .map(SslHandshakeFailure::metricName)
                .orElse(MetricDefinitions.SSL_HANDSHAKE_FAILURE_UNKNOWN);
        metric.add(metricName, 1L, metric.createContext(createDimensions(event)));
    }

    @Override
    public void handshakeSucceeded(Event event) {
        SSLSession session = event.getSSLEngine().getSession();
        Map<String, Object> dimensions = new HashMap<>(createDimensions(event));
        dimensions.put(MetricDefinitions.TLS_VERSION_DIMENSION, knownOrOther(TlsContext.ALLOWED_PROTOCOLS, session.getProtocol()));
        dimensions.put(MetricDefinitions.CIPHER_SUITE_DIMENSION, knownOrOther(TlsContext.ALLOWED_CIPHER_SUITES, session.getCipherSuite()));
        metric.add(MetricDefinitions.SSL_HANDSHAKE_SUCCESS, 1L, metric.createContext(Map.copyOf(dimensions)));
    }

    private Map<String, Object> createDimensions(Event event) {
        Map<String, Object> dimensions = new HashMap<>();
        dimensions.put(MetricDefinitions.NAME_DIMENSION, connectorName);
        dimensions.put(MetricDefinitions.PORT_DIMENSION, listenPort);
        return Map.copyOf(dimensions);
    }

    private static String knownOrOther(Set<String> known, String value) {
        return value != null && known.contains(value) ? value : OTHER;
    }
}
