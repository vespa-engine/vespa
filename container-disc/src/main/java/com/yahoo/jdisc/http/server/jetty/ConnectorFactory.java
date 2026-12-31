// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.jdisc.http.server.jetty;

import ai.vespa.metrics.ContainerMetrics;
import com.yahoo.component.annotation.Inject;
import com.yahoo.jdisc.Metric;
import com.yahoo.jdisc.http.ConnectorConfig;
import com.yahoo.jdisc.http.SslProvider;
import com.yahoo.jdisc.http.ssl.impl.DefaultConnectorSsl;
import com.yahoo.security.tls.MixedMode;
import com.yahoo.security.tls.TransportSecurityUtils;
import com.yahoo.text.Text;
import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory;
import org.eclipse.jetty.http.ComplianceViolation;
import org.eclipse.jetty.http.HttpCompliance;
import org.eclipse.jetty.http.UriCompliance;
import org.eclipse.jetty.http2.server.AbstractHTTP2ServerConnectionFactory;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory;
import org.eclipse.jetty.io.RateControl;
import org.eclipse.jetty.io.WindowRateControl;
import org.eclipse.jetty.server.ConnectionFactory;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.DetectorConnectionFactory;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.ProxyConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.Attributes;
import org.eclipse.jetty.util.HostPort;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import static com.yahoo.security.tls.MixedMode.DISABLED;
import static com.yahoo.security.tls.MixedMode.PLAINTEXT_CLIENT_MIXED_SERVER;
import static com.yahoo.security.tls.MixedMode.TLS_CLIENT_MIXED_SERVER;

/**
 * @author Einar M R Rosenvinge
 * @author bjorncs
 */
public class ConnectorFactory {

    private static final Logger log = Logger.getLogger(ConnectorFactory.class.getName());

    private final ConnectorConfig connectorConfig;
    private final SslProvider sslProvider;

    @Inject
    public ConnectorFactory(ConnectorConfig connectorConfig,
                            SslProvider sslProvider) {
        runtimeConnectorConfigValidation(connectorConfig);
        this.connectorConfig = connectorConfig;
        this.sslProvider = sslProvider;
    }

    // Perform extra connector config validation that can only be performed at runtime,
    // e.g. due to TLS configuration through environment variables.
    private static void runtimeConnectorConfigValidation(ConnectorConfig config) {
        validateProxyProtocolConfiguration(config);
    }

    private static void validateProxyProtocolConfiguration(ConnectorConfig config) {
        ConnectorConfig.ProxyProtocol proxyProtocolConfig = config.proxyProtocol();
        if (proxyProtocolConfig.enabled()) {
            boolean tlsMixedModeEnabled = TransportSecurityUtils.getInsecureMixedMode() != DISABLED;
            if (!isSslEffectivelyEnabled(config) || tlsMixedModeEnabled) {
                throw new IllegalArgumentException("Proxy protocol can only be enabled if connector is effectively HTTPS only");
            }
        }
    }

    public ConnectorConfig getConnectorConfig() {
        return connectorConfig;
    }

    JDiscServerConnector createConnector(Metric metric, Server server) {
        return new JDiscServerConnector(
                connectorConfig, metric, server, createConnectionFactories(metric).toArray(ConnectionFactory[]::new));
    }

    private List<ConnectionFactory> createConnectionFactories(Metric metric) {
        boolean vespaTlsEnabled = TransportSecurityUtils.isTransportSecurityEnabled() && connectorConfig.implicitTlsEnabled();
        MixedMode tlsMixedMode = TransportSecurityUtils.getInsecureMixedMode();
        if (connectorConfig.ssl().enabled() || (vespaTlsEnabled && tlsMixedMode == DISABLED)) {
            return connectionFactoriesForHttps(metric);
        } else if (vespaTlsEnabled) {
            if (tlsMixedMode != TLS_CLIENT_MIXED_SERVER && tlsMixedMode != PLAINTEXT_CLIENT_MIXED_SERVER) {
                throw new IllegalArgumentException("Unknown mixed mode " + tlsMixedMode);
            }
            return connectionFactoriesForTlsMixedMode(metric);
        } else {
            return connectorConfig.http2Enabled()
                    ? List.of(newHttp1ConnectionFactory(metric), newHttp2ClearTextConnectionFactory(metric))
                    : List.of(newHttp1ConnectionFactory(metric));
        }
    }

    private List<ConnectionFactory> connectionFactoriesForHttps(Metric metric) {
        List<ConnectionFactory> factories = new ArrayList<>();
        ConnectorConfig.ProxyProtocol proxyProtocolConfig = connectorConfig.proxyProtocol();
        HttpConnectionFactory http1Factory = newHttp1ConnectionFactory(metric);
        ALPNServerConnectionFactory alpnFactory;
        SslConnectionFactory sslFactory;
        if (connectorConfig.http2Enabled()) {
            alpnFactory = newAlpnConnectionFactory();
            sslFactory = newSslConnectionFactory(metric, alpnFactory);
        } else {
            alpnFactory = null;
            sslFactory = newSslConnectionFactory(metric, http1Factory);
        }
        if (proxyProtocolConfig.enabled()) {
            factories.add(newProxyProtocolConnectionFactory(sslFactory, proxyProtocolConfig.mixedMode()));
        }
        factories.add(sslFactory);
        if (connectorConfig.http2Enabled()) factories.add(alpnFactory);
        factories.add(http1Factory);
        if (connectorConfig.http2Enabled()) factories.add(newHttp2ConnectionFactory(metric));
        return List.copyOf(factories);
    }

    private List<ConnectionFactory> connectionFactoriesForTlsMixedMode(Metric metric) {
        log.warning(Text.format("TLS mixed mode enabled for port %d - HTTP/2 and proxy-protocol are not supported",
                connectorConfig.listenPort()));
        HttpConnectionFactory httpFactory = newHttp1ConnectionFactory(metric);
        SslConnectionFactory sslFactory = newSslConnectionFactory(metric, httpFactory);
        DetectorConnectionFactory detectorFactory = newDetectorConnectionFactory(sslFactory);
        return List.of(detectorFactory, httpFactory, sslFactory);
    }

    private HttpConfiguration newHttpConfiguration(Metric metric) {
        HttpConfiguration httpConfig = new HttpConfiguration();
        httpConfig.setSendDateHeader(true);
        httpConfig.setSendServerVersion(false);
        httpConfig.setSendXPoweredBy(false);
        httpConfig.setHeaderCacheSize(connectorConfig.headerCacheSize());
        httpConfig.setOutputBufferSize(connectorConfig.outputBufferSize());
        httpConfig.setRequestHeaderSize(connectorConfig.requestHeaderSize());
        httpConfig.setResponseHeaderSize(connectorConfig.responseHeaderSize());
        httpConfig.addComplianceViolationListener(new HttpComplianceViolationListener(metric));
        // By default, Jetty only notifies listeners about violations it allows (i.e. violations permitted by
        // the configured compliance mode, where the request is processed as normal). Also notify about violations
        // it rejects (i.e. not permitted by the compliance mode, where Jetty responds with 400 Bad Request).
        // HttpComplianceViolationListener.isCounted() decides which of these to count in the metric.
        httpConfig.setNotifyForbiddenComplianceViolations(true);

        // Disable use of ByteBuffer.allocateDirect()
        httpConfig.setUseInputDirectByteBuffers(false);
        httpConfig.setUseOutputDirectByteBuffers(false);

        httpConfig.setHttpCompliance(newHttpCompliance(connectorConfig));

        // Preserve the case of header values as received (e.g. 'charset=UTF-8') instead of using Jetty's cached values
        httpConfig.setHeaderCacheCaseSensitive(true);

        // Sets the maximum amount of reads that can be done by the HttpStream.
        // if the content is not fully consumed by the application.
        // Overriding to a higher value to avoid unnecessary connection resets on application layer back-pressure.
        httpConfig.setMaxUnconsumedRequestContentReads(64);

        // TODO Vespa 9 Use default URI compliance (LEGACY == old Jetty 9.4 compliance)
        httpConfig.setUriCompliance(UriCompliance.LEGACY);
        if (isSslEffectivelyEnabled(connectorConfig)) {
            // Explicitly disable SNI checking as Jetty's SNI checking trust manager is not part of our SSLContext trust manager chain
            httpConfig.addCustomizer(new SecureRequestCustomizer(false, false, -1, false));
        }
        String serverNameFallback = connectorConfig.serverName().fallback();
        if (!serverNameFallback.isBlank()) {
            httpConfig.setServerAuthority(new HostPort(serverNameFallback));
        }
        return httpConfig;
    }

    private static HttpCompliance newHttpCompliance(ConnectorConfig cfg) {
        var jettyViolationsAllowed = cfg.compliance().httpViolations().stream()
                .map(name -> {
                    try {
                        return HttpCompliance.Violation.valueOf(name);
                    } catch (IllegalArgumentException e) {
                        log.warning(Text.format("Ignoring unknown violation '%s'", name));
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .toList();
        if (jettyViolationsAllowed.isEmpty()) return HttpCompliance.RFC7230;
        log.info(Text.format("Disabling HTTP compliance checks for port %d: %s",
                        cfg.listenPort(),
                        jettyViolationsAllowed.stream().map(HttpCompliance.Violation::getName).toList()));
        return HttpCompliance.RFC7230.with(
                "RFC7230_VESPA",
                jettyViolationsAllowed.toArray(HttpCompliance.Violation[]::new));
    }

    private HttpConnectionFactory newHttp1ConnectionFactory(Metric metric) {
        return new HttpConnectionFactory(newHttpConfiguration(metric));
    }

    private HTTP2ServerConnectionFactory newHttp2ConnectionFactory(Metric metric) {
        HTTP2ServerConnectionFactory factory = new HTTP2ServerConnectionFactory(newHttpConfiguration(metric));
        setHttp2Config(factory);
        return factory;
    }

    private HTTP2CServerConnectionFactory newHttp2ClearTextConnectionFactory(Metric metric) {
        HTTP2CServerConnectionFactory factory = new HTTP2CServerConnectionFactory(newHttpConfiguration(metric));
        setHttp2Config(factory);
        return factory;
    }

    private void setHttp2Config(AbstractHTTP2ServerConnectionFactory factory) {
        factory.setStreamIdleTimeout(toMillis(connectorConfig.http2().streamIdleTimeout()));
        factory.setMaxConcurrentStreams(connectorConfig.http2().maxConcurrentStreams());
        factory.setInitialSessionRecvWindow(1 << 24);
        factory.setInitialStreamRecvWindow(1 << 20);
        int maxRateControlEvents = connectorConfig.http2().maxRateControlEvents();
        if (maxRateControlEvents > 0) {
            factory.setRateControlFactory(new WindowRateControl.Factory(maxRateControlEvents));
        } else if (maxRateControlEvents < 0) {
            factory.setRateControlFactory(new RateControl.Factory() {});
        }
    }

    private SslConnectionFactory newSslConnectionFactory(Metric metric, ConnectionFactory wrappedFactory) {
        var fac = new SslConnectionFactory(createSslContextFactory(), wrappedFactory.getProtocol());
        fac.setDirectBuffersForDecryption(false);
        fac.setDirectBuffersForEncryption(false);
        fac.addBean(new SslHandshakeMetricsListener(metric, connectorConfig.name(), connectorConfig.listenPort()));
        return fac;
    }

    private SslContextFactory.Server createSslContextFactory() {
        DefaultConnectorSsl ssl = new DefaultConnectorSsl();
        sslProvider.configureSsl(ssl, connectorConfig.name(), connectorConfig.listenPort());
        return ssl.createSslContextFactory();
    }

    private ALPNServerConnectionFactory newAlpnConnectionFactory() {
        ALPNServerConnectionFactory factory = new ALPNServerConnectionFactory("h2", "http/1.1");
        factory.setDefaultProtocol("http/1.1");
        return factory;
    }

    private DetectorConnectionFactory newDetectorConnectionFactory(ConnectionFactory.Detecting... alternatives) {
        // Note: Detector connection factory with single alternative will fallback to next protocol in connection factory list
        return new DetectorConnectionFactory(alternatives);
    }

    private ProxyConnectionFactory newProxyProtocolConnectionFactory(ConnectionFactory wrapped, boolean mixedMode) {
        return mixedMode
                ? new ProxyConnectionFactory(wrapped.getProtocol())
                : new MandatoryProxyConnectionFactory(wrapped.getProtocol());
    }

    private static boolean isSslEffectivelyEnabled(ConnectorConfig config) {
        return config.ssl().enabled()
                || (config.implicitTlsEnabled() && TransportSecurityUtils.isTransportSecurityEnabled());
    }

    private static long toMillis(double seconds) { return (long)(seconds * 1000); }

    /**
     * A {@link ProxyConnectionFactory} which disables the default behaviour of upgrading to
     * next protocol when proxy protocol is not detected.
     */
    private static class MandatoryProxyConnectionFactory extends ProxyConnectionFactory {
        MandatoryProxyConnectionFactory(String next) { super(next); }
        @Override protected String findNextProtocol(Connector __) { return null; }
    }

    private record HttpComplianceViolationListener(Metric metric) implements ComplianceViolation.Listener {
        // Jetty initializes one listener per channel (i.e. per HTTP/1 connection or HTTP/2 stream)
        @Override public ComplianceViolation.Listener initialize() { return new PerRequestListener(metric); }

        @Override
        public void onComplianceViolation(ComplianceViolation.Event e) { if (isCounted(e)) report(metric, e); }

        /**
         * Decides whether a violation is counted in the metric. {@link ComplianceViolation.Event#allowed()} is true when
         * the configured compliance mode permits the violation and Jetty processes the request as normal, and false when
         * Jetty rejects the request with 400 Bad Request.
         * <ul>
         *   <li>URI violations are counted only when rejected. Vespa uses {@link UriCompliance#LEGACY}, which allows many
         *       harmless violations, e.g. an encoded slash (%2F) in a path, which the feed client and CLI use for document IDs
         *       containing a slash. Counting those would be noise.</li>
         *   <li>Other (HTTP) violations are counted only when allowed, i.e. when a client breaks the spec and the request
         *       is still processed.</li>
         * </ul>
         * This keeps the meaning the metric had with Jetty 12.0, which only notified listeners about rejected URI violations
         * and allowed HTTP violations.
         */
        private static boolean isCounted(ComplianceViolation.Event e) {
            return e.violation() instanceof UriCompliance.Violation ? ! e.allowed() : e.allowed();
        }

        private static void report(Metric metric, ComplianceViolation.Event e) {
            log.fine(() -> Text.format("Compliance violation: mode=%s, violation=%s", e.mode().getName(), e.violation().getName()));
            var ctx = metric.createContext(Map.of("mode", e.mode().getName(), "violation", e.violation().getName()));
            metric.add(ContainerMetrics.JETTY_HTTP_COMPLIANCE_VIOLATION.baseName(), 1L, ctx);
        }

        /** Jetty may report the same violation multiple times for a request, so report each violation only once per request. */
        private static class PerRequestListener implements ComplianceViolation.Listener {
            private final Metric metric;
            private final Set<ComplianceViolation> reported = ConcurrentHashMap.newKeySet();

            PerRequestListener(Metric metric) { this.metric = metric; }

            @Override
            public void onComplianceViolation(ComplianceViolation.Event e) {
                if (isCounted(e) && reported.add(e.violation())) report(metric, e);
            }

            @Override public void onRequestEnd(Attributes request) { reported.clear(); }
        }
    }
}
