// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.jdisc.http.server.jetty;

import com.yahoo.jdisc.Metric;
import org.eclipse.jetty.io.ssl.SslHandshakeListener;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSession;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author mortent
 */
public class SslHandshakeMetricsListenerTest {

    private Metric metrics = mock(Metric.class);
    SslHandshakeMetricsListener listener = new SslHandshakeMetricsListener(metrics, "connector", 1234);

    @Test
    void includes_client_ip_dimension_present_when_peer_available() {
        listener.handshakeFailed(handshakeEvent(true), new SSLHandshakeException("Empty server certificate chain"));
        verify(metrics).createContext(eq(Map.of("serverName", "connector", "serverPort", 1234)));
    }

    @Test
    void does_not_include_client_ip_dimension_present_when_peer_unavailable() {
        listener.handshakeFailed(handshakeEvent(false), new SSLHandshakeException("Empty server certificate chain"));
        verify(metrics).createContext(eq(Map.of("serverName", "connector", "serverPort", 1234)));
    }

    @Test
    void reports_tls_version_and_cipher_suite_on_success() {
        listener.handshakeSucceeded(handshakeEvent("TLSv1.3", "TLS_AES_256_GCM_SHA384"));
        verify(metrics).createContext(eq(Map.of(
                "serverName", "connector", "serverPort", 1234,
                "tlsVersion", "TLSv1.3", "cipherSuite", "TLS_AES_256_GCM_SHA384")));
        verify(metrics).add(eq("jdisc.http.ssl.handshake.success"), eq(1L), any());
    }

    @Test
    void maps_unknown_tls_version_and_cipher_suite_to_other() {
        listener.handshakeSucceeded(handshakeEvent("TLSv1.1", "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA"));
        verify(metrics).createContext(eq(Map.of(
                "serverName", "connector", "serverPort", 1234,
                "tlsVersion", "other", "cipherSuite", "other")));
    }

    @SuppressWarnings("removal")
    private SslHandshakeListener.Event handshakeEvent(String protocol, String cipherSuite) {
        var session = mock(SSLSession.class);
        when(session.getProtocol()).thenReturn(protocol);
        when(session.getCipherSuite()).thenReturn(cipherSuite);
        var sslEngine = mock(SSLEngine.class);
        when(sslEngine.getSession()).thenReturn(session);
        return new SslHandshakeListener.Event(sslEngine); // deprecated constructor
    }

    @SuppressWarnings("removal")
    private SslHandshakeListener.Event handshakeEvent(boolean includePeer) {
        var sslEngine = mock(SSLEngine.class);
        if(includePeer) when(sslEngine.getPeerHost()).thenReturn("127.0.0.1");
        return new SslHandshakeListener.Event(sslEngine); // deprecated constructor
    }
}
