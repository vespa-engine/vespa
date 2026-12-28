// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

package ai.vespa.feed.client.impl;

import ai.vespa.feed.client.FeedClientBuilder.Compression;
import ai.vespa.feed.client.HttpResponse;
import org.eclipse.jetty.client.Authentication;
import org.eclipse.jetty.client.BufferingResponseListener;
import org.eclipse.jetty.client.BytesRequestContent;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.HttpProxy;
import org.eclipse.jetty.client.MultiplexConnectionPool;
import org.eclipse.jetty.client.Origin;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.Response;
import org.eclipse.jetty.client.Result;
import org.eclipse.jetty.client.RetryableRequestException;
import org.eclipse.jetty.client.WWWAuthenticationProtocolHandler;
import org.eclipse.jetty.client.transport.HttpClientConnectionFactory;
import org.eclipse.jetty.client.transport.HttpClientTransportDynamic;
import org.eclipse.jetty.http.HttpCookieStore;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http2.client.HTTP2Client;
import org.eclipse.jetty.http2.client.transport.ClientConnectionFactoryOverHTTP2;
import org.eclipse.jetty.io.ClientConnectionFactory;
import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.util.Jetty;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.SocketAddressResolver;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.eclipse.jetty.util.component.AbstractLifeCycle;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

import static ai.vespa.feed.client.FeedClientBuilder.Compression.auto;
import static ai.vespa.feed.client.FeedClientBuilder.Compression.gzip;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.eclipse.jetty.http.MimeTypes.Type.APPLICATION_JSON;

/**
 * Client implementation based on Jetty HTTP Client
 *
 * @author bjorncs
 */
class JettyCluster implements Cluster {
    private static final Logger log = Logger.getLogger(JettyCluster.class.getName());

    // Socket timeout must be longer than the longest feasible response timeout
    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(15);

    private final List<EndpointClient> clients;  // one per connection per endpoint
    private final QueuedThreadPool executor;      // shared across all HttpClients
    private final Compression compression;

    JettyCluster(FeedClientBuilderImpl b) throws IOException {
        int selectorThreads = b.connectionsPerEndpoint * b.endpoints.size();
        int workerThreads = Math.max(Math.min(Runtime.getRuntime().availableProcessors(), 64), 8);
        QueuedThreadPool pool = new QueuedThreadPool(workerThreads + selectorThreads);
        pool.setName("feedclient");
        this.executor = pool;
        try { pool.start(); } catch (Exception e) { throw new IOException(e); }
        List<EndpointClient> list = new ArrayList<>();
        for (URI endpoint : b.endpoints)
            for (int i = 0; i < b.connectionsPerEndpoint; i++)
                list.add(new EndpointClient(endpoint, createHttpClient(b, executor)));
        this.clients = List.copyOf(list);
        this.compression = b.compression;
    }

    @Override
    public void dispatch(HttpRequest req, CompletableFuture<HttpResponse> vessel) {
        executor.execute(() -> {
            EndpointClient client = findLeastBusyEndpoint(clients);
            client.inflight.incrementAndGet();
            // Decrement inflight when vessel completes for any reason (normal, exception, or safety timeout)
            vessel.whenComplete((__, ___) -> client.inflight.decrementAndGet());
            try {
                long reqTimeoutMillis = req.timeLeft().toMillis();
                if (reqTimeoutMillis <= 0) {
                    log.log(Level.FINE, () ->
                            String.format(Locale.ROOT, "Request %s (%s) timed out after '%s' ms",
                                    req, System.identityHashCode(vessel), req.timeout()));
                    vessel.completeExceptionally(new TimeoutException("operation timed out after '" + req.timeout() + "'"));
                    return;
                }
                Request jettyReq = client.httpClient.newRequest(URI.create(client.uri + req.pathAndQuery()))
                        .version(HttpVersion.HTTP_2)
                        .method(HttpMethod.fromString(req.method()))
                        .headers(hs -> req.headers().forEach((k, v) -> hs.put(k, v.get())))
                        .idleTimeout(reqTimeoutMillis, MILLISECONDS)
                        .timeout(reqTimeoutMillis, MILLISECONDS);
                if (req.body() != null) {
                    boolean shouldCompress = compression == gzip || compression == auto && req.body().length > 512;
                    byte[] bytes;
                    if (shouldCompress) {
                        ByteArrayOutputStream buffer = new ByteArrayOutputStream(1 << 10);
                        try (GZIPOutputStream zip = new GZIPOutputStream(buffer)) {
                            zip.write(req.body());
                        } catch (IOException e) { throw new UncheckedIOException(e); }
                        bytes = buffer.toByteArray();
                        jettyReq.headers(hs -> hs.add(HttpHeader.CONTENT_ENCODING, "gzip"));
                    } else {
                        bytes = req.body();
                    }
                    jettyReq.body(new BytesRequestContent(APPLICATION_JSON.asString(), bytes));
                }
                log.log(Level.FINE, () ->
                        String.format(Locale.ROOT, "Dispatching request %s (%s) with timeout %d ms",
                                req, System.identityHashCode(vessel), reqTimeoutMillis));
                jettyReq.send(new BufferingResponseListener() {
                    @Override
                    public void onComplete(Result result) {
                        log.log(Level.FINER, () ->
                                String.format(Locale.ROOT, "Completed request %s (%s): %s",
                                        req, System.identityHashCode(vessel),
                                        result.isFailed()
                                                ? result.getFailure().toString() : result.getResponse().getStatus()));
                        if (result.isFailed()) {
                            if (result.getFailure() instanceof RetryableRequestException)
                                // Request can be safely retried as it was cancelled locally
                                // https://github.com/jetty/jetty.project/issues/13131
                                vessel.completeExceptionally(new RetryableException(result.getFailure()));
                            else
                                vessel.completeExceptionally(result.getFailure());
                        }
                        else vessel.complete(new JettyResponse(result.getResponse(), getContent()));
                    }
                });
                // Safety net: Jetty 12.0.33 may fail to invoke the response listener callback when a connection
                // fails during a race between channel acquisition and HTTP/2 stream creation.
                // The internal request timeout safety net (CyclicTimeouts) may also be destroyed prematurely.
                // Ensure the vessel always completes within a bounded time.
                vessel.orTimeout(reqTimeoutMillis + 5_000, MILLISECONDS);
            } catch (Throwable t) {
                log.log(t instanceof Exception ? Level.FINE : Level.WARNING, "Failed to dispatch request: " + req, t.getMessage());
                vessel.completeExceptionally(t);
            }
        });
    }

    @Override
    public void close() {
        Exception failure = null;
        for (EndpointClient c : clients) {
            try { c.httpClient.stop(); }
            catch (Exception e) {
                if (failure == null) failure = e; else failure.addSuppressed(e);
            }
        }
        try { executor.stop(); }
        catch (Exception e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        if (failure != null) throw new RuntimeException(failure);
    }

    private static HttpClient createHttpClient(FeedClientBuilderImpl b, Executor sharedExecutor) throws IOException {
        SslContextFactory.Client clientSslCtxFactory = new SslContextFactory.Client();
        clientSslCtxFactory.setSslContext(b.constructSslContext());
        if (b.hostnameVerifier != null) {
            clientSslCtxFactory.setHostnameVerifier(b.hostnameVerifier);
            // Disable built-in hostname verification in the JDK's TLS implementation
            clientSslCtxFactory.setEndpointIdentificationAlgorithm(null);
        }
        ClientConnector connector = new ClientConnector();
        connector.setExecutor(sharedExecutor);
        connector.setSslContextFactory(clientSslCtxFactory);
        connector.setIdleTimeout(IDLE_TIMEOUT);
        connector.setConnectTimeout(Duration.ofSeconds(30));
        HTTP2Client h2Client = new HTTP2Client(connector);
        h2Client.setMaxConcurrentPushedStreams(b.maxStreamsPerConnection);
        // Set the HTTP/2 flow control windows very large to cause TCP congestion instead of HTTP/2 flow control congestion.
        int initialWindow = Integer.MAX_VALUE;
        h2Client.setInitialSessionRecvWindow(initialWindow);
        h2Client.setInitialStreamRecvWindow(initialWindow);
        // Need HTTP/1.1 for tunnel using CONNECT method
        ClientConnectionFactory.Info h1 = HttpClientConnectionFactory.HTTP11;
        ClientConnectionFactory.Info http2 = new ClientConnectionFactoryOverHTTP2.HTTP2(h2Client);
        HttpClientTransportDynamic transport = new HttpClientTransportDynamic(connector, http2, h1);
        int maxStreams = b.maxStreamsPerConnection;
        transport.setConnectionPoolFactory(dest -> {
            MultiplexConnectionPool pool = new MultiplexConnectionPool(dest, 1, maxStreams);
            pool.setMaxDuration(b.connectionTtl.toMillis());
            return pool;
        });
        HttpClient httpClient = new HttpClient(transport);
        httpClient.setMaxRequestsQueuedPerDestination(Integer.MAX_VALUE);
        httpClient.setFollowRedirects(false);
        httpClient.setUserAgentField(
                new HttpField(HttpHeader.USER_AGENT, String.format(Locale.ROOT, "vespa-feed-client/%s (Jetty:%s)", Vespa.VERSION, Jetty.VERSION)));
        // Stop client from trying different IP address when TLS handshake fails
        httpClient.setSocketAddressResolver(new Ipv4PreferringResolver(httpClient, Duration.ofSeconds(10)));
        httpClient.setHttpCookieStore(new HttpCookieStore.Empty());

        if (b.proxy != null) addProxyConfiguration(b, httpClient);
        try { httpClient.start(); } catch (Exception e) { throw new IOException(e); }
        // Must be removed after client has started
        httpClient.getProtocolHandlers().remove(WWWAuthenticationProtocolHandler.NAME);
        return httpClient;
    }

    private static void addProxyConfiguration(FeedClientBuilderImpl b, HttpClient httpClient) throws IOException {
        Origin.Address address = new Origin.Address(b.proxy.getHost(), b.proxy.getPort());
        Map<String, Supplier<String>> proxyHeadersCopy = new TreeMap<>(b.proxyRequestHeaders);
        if (b.proxy.getScheme().equals("https")) {
            SslContextFactory.Client proxySslCtxFactory = new SslContextFactory.Client();
            if (b.proxyHostnameVerifier != null) {
                proxySslCtxFactory.setHostnameVerifier(b.proxyHostnameVerifier);
                // Disable built-in hostname verification in the JDK's TLS implementation
                proxySslCtxFactory.setEndpointIdentificationAlgorithm(null);
            }
            proxySslCtxFactory.setSslContext(b.constructProxySslContext());
            try { proxySslCtxFactory.start(); } catch (Exception e) { throw new IOException(e); }
            httpClient.getProxyConfiguration().addProxy(new HttpProxy(address, proxySslCtxFactory));
            URI proxyUri = URI.create(endpointUri(b.proxy));
            httpClient.getAuthenticationStore().addAuthenticationResult(new Authentication.Result() {
                @Override public URI getURI() { return proxyUri; }
                @Override public void apply(Request r) {
                    r.headers(hs -> proxyHeadersCopy.forEach((k, v) -> hs.add(k, v.get())));
                }
            });
        } else {
            httpClient.getProxyConfiguration().addProxy(new HttpProxy(address, false));
            // Bug in Jetty cause authentication result to be ignored for HTTP/1.1 CONNECT requests
            httpClient.getRequestListeners().addHeadersListener(new Request.Listener() {
                @Override
                public void onHeaders(Request r) {
                    if (HttpMethod.CONNECT.is(r.getMethod()))
                        r.headers(hs -> proxyHeadersCopy.forEach((k, v) -> hs.add(k, v.get())));
                }
            });
        }
    }

    private static EndpointClient findLeastBusyEndpoint(List<EndpointClient> clients) {
        EndpointClient leastBusy = clients.get(0);
        int minInflight = leastBusy.inflight.get();
        for (int i = 1; i < clients.size(); i++) {
            EndpointClient client = clients.get(i);
            int inflight = client.inflight.get();
            if (inflight < minInflight) {
                leastBusy = client;
                minInflight = inflight;
            }
        }
        return leastBusy;
    }

    private static int portOf(URI u) {
        return u.getPort() == -1 ? u.getScheme().equals("http") ? 80 : 443 : u.getPort();
    }

    private static String endpointUri(URI uri) {
        return String.format(Locale.ROOT, "%s://%s:%s", uri.getScheme(), uri.getHost(), portOf(uri));
    }

    static class JettyResponse implements HttpResponse {
        static final String IGNORED_OPERATION_HEADER = "X-Vespa-Ignored-Operation";

        final Response response;
        final byte[] content;

        JettyResponse(Response response, byte[] content) { this.response = response; this.content = content; }

        @Override public int code() { return response.getStatus(); }
        @Override public byte[] body() { return content; }
        @Override public String contentType() { return response.getHeaders().get(HttpHeader.CONTENT_TYPE); }
        @Override public boolean ignoredOperation() { return "true".equalsIgnoreCase(response.getHeaders().get(IGNORED_OPERATION_HEADER)); }
    }

    private static class EndpointClient {
        final HttpClient httpClient;
        final AtomicInteger inflight = new AtomicInteger();
        final String uri;
        EndpointClient(URI endpoint, HttpClient httpClient) {
            this.uri = endpointUri(endpoint);
            this.httpClient = httpClient;
        }
    }

    private static class Ipv4PreferringResolver extends AbstractLifeCycle implements SocketAddressResolver {

        final HttpClient client;
        final Duration timeout;
        SocketAddressResolver.Async instance;

        Ipv4PreferringResolver(HttpClient client, Duration timeout) { this.client = client; this.timeout = timeout; }

        @Override
        protected void doStart() {
            this.instance = new SocketAddressResolver.Async(client.getExecutor(), client.getScheduler(), timeout.toMillis());
        }

        @Override
        public void resolve(String host, int port, Promise<List<InetSocketAddress>> promise) {
            instance.resolve(host, port, new Promise.Wrapper<List<InetSocketAddress>>(promise) {
                @Override
                public void succeeded(List<InetSocketAddress> result) {
                    if (result.size() <= 1) {
                        getPromise().succeeded(result);
                        return;
                    }
                    List<InetSocketAddress> ipv4Addresses = result.stream()
                            .filter(addr -> addr.getAddress() instanceof Inet4Address).collect(Collectors.toList());
                    if (ipv4Addresses.isEmpty()) {
                        getPromise().succeeded(result);
                        return;
                    }
                    getPromise().succeeded(ipv4Addresses);
                }
            });
        }
    }
}
