// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.handler;

import ai.vespa.cloud.ZoneInfo;
import com.yahoo.component.ComponentId;
import com.yahoo.component.provider.ComponentRegistry;
import com.yahoo.container.QrSearchersConfig;
import com.yahoo.container.core.ChainsConfig;
import com.yahoo.container.core.ContainerHttpConfig;
import com.yahoo.container.jdisc.HttpRequest;
import com.yahoo.container.jdisc.HttpResponse;
import com.yahoo.container.jdisc.RequestHandlerTestDriver;
import com.yahoo.container.jdisc.ThreadedHttpRequestHandler;
import com.yahoo.jdisc.Request;
import com.yahoo.jdisc.test.MockMetric;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.process.OverloadException;
import com.yahoo.language.process.TimeoutException;
import com.yahoo.language.simple.SimpleLinguistics;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.search.Searcher;
import com.yahoo.search.config.IndexInfoConfig;
import com.yahoo.search.grouping.result.Group;
import com.yahoo.search.grouping.result.RootId;
import com.yahoo.search.query.profile.compiled.CompiledQueryProfileRegistry;
import com.yahoo.search.rendering.XmlRenderer;
import com.yahoo.search.result.ErrorMessage;
import com.yahoo.search.result.Hit;
import com.yahoo.search.result.Relevance;
import com.yahoo.search.schema.Cluster;
import com.yahoo.search.schema.RankProfile;
import com.yahoo.search.schema.Schema;
import com.yahoo.search.schema.SchemaInfo;
import com.yahoo.search.searchchain.Execution;
import com.yahoo.search.searchchain.ExecutionFactory;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorType;
import com.yahoo.vespa.configdefinition.SpecialtokensConfig;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author bratseth
 */
public class SearchHandlerTest {

    @Test
    void testNullQuery() {
        try (var tester = new SearchHandlerTester()) {
            assertEquals("""
                                 <?xml version="1.0" encoding="utf-8" ?>
                                 <result total-hit-count="0">
                                   <hit relevancy="1.0">
                                     <field name="relevancy">1.0</field>
                                     <field name="uri">testHit</field>
                                   </hit>
                                 </result>
                                 """,
                         tester.sendRequest("http://localhost?format=xml").readAll()
            );
        }
    }

    @Test
    void testNonExistingRuleBase() {
        try (var tester = new SearchHandlerTester()) {
            var responseHandler = tester.sendRequest("http://localhost/search/?query=test&searchChain=semantic&rules.rulebase=fake");
            String response = responseHandler.readAll();
            assertEquals(400, responseHandler.getStatus());
            assertTrue(response.contains("Requested rule base 'fake' does not exist"), response);
        }
    }

    @Test
    void testFailing() {
        try (var tester = new SearchHandlerTester()) {
            assertTrue(tester.sendRequest("http://localhost?query=test&searchChain=classLoadingError").readAll().contains("NoClassDefFoundError"));
        }
    }

    @Test
    void testTimeout() {
        try (var tester = new SearchHandlerTester()) {
            // 1µs is truncated to 0ms, so this will always time out.
            assertTrue(tester.sendRequest("http://localhost?query=test&timeout=1µs").readAll().contains("Timed out"));
        }
    }

    @Test
    synchronized void testPluginError() {
        try (var tester = new SearchHandlerTester()) {
            assertTrue(tester.sendRequest("http://localhost?query=test&searchChain=exceptionInPlugin").readAll().contains("NullPointerException"));
        }
    }

    @Test
    void testTimeoutInPluginReturnsTimeout() {
        try (var tester = new SearchHandlerTester()) {
            var response = tester.sendRequest("http://localhost?query=test&searchChain=timeoutInPlugin");
            response.readAll();
            assertEquals(504, response.getStatus());
        }
    }

    @Test
    void testOverloadInPluginReturnsTooManyRequests() {
        try (var tester = new SearchHandlerTester()) {
            var response = tester.sendRequest("http://localhost?query=test&searchChain=overloadInPlugin");
            var body = response.readAll();
            assertEquals(429, response.getStatus());
            assertTrue(body.contains("\"summary\":\"Overloaded\""), body);
        }
    }

    @Test
    synchronized void testWorkingReconfiguration() {
        try (var tester = new SearchHandlerTester()) {
            tester.assertJsonResult("http://localhost?query=abc");

            tester.reconfigure("handlers2");
            SearchHandler newSearchHandler = tester.fetchSearchHandler();
            assertNotSame(tester.searchHandler, newSearchHandler, "Have a new instance of the search handler");
            assertNotNull(tester.fetchSearchHandler().getSearchChainRegistry().getChain("hello"), "Have the new search chain");
            assertNull(tester.fetchSearchHandler().getSearchChainRegistry().getChain("classLoadingError"), "Don't have the new search chain");
            try (RequestHandlerTestDriver newDriver = new RequestHandlerTestDriver(newSearchHandler)) {
                tester.assertJsonResult("http://localhost?query=abc", newDriver);
            }
        }
    }

    @Test
    void testResponseBasics() {
        Query q = new Query("?query=dummy&tracelevel=3");
        q.trace("nalle", 1);
        Result r = new Result(q);
        r.hits().addError(ErrorMessage.createUnspecifiedError("bamse"));
        r.hits().add(new Hit("http://localhost/dummy", 0.5));
        HttpSearchResponse s = new HttpSearchResponse(200, r, q, new XmlRenderer());
        assertEquals("text/xml", s.getContentType());
        assertNull(s.getCoverage());
        assertEquals("query 'WEAKAND dummy'", s.getParsedQuery());
        assertEquals(500, s.getTiming().getTimeout());
    }

    @Test
    void testRequests() {
        try (var tester = new SearchHandlerTester("config_yql")) {
            SearchHandler newSearchHandler = tester.fetchSearchHandler();
            try (RequestHandlerTestDriver newDriver = new RequestHandlerTestDriver(newSearchHandler)) {
                RequestHandlerTestDriver.MockResponseHandler responseHandler = newDriver.sendRequest(
                        "http://localhost/search/?query=foo");
                responseHandler.readAll();
                assertEquals(200, responseHandler.getStatus());
                assertEquals(Request.RequestType.READ, responseHandler.getResponse().getRequestType());

                responseHandler = newDriver.sendRequest(
                        "http://localhost/search/?yql=select%20*%20from%20foo%20where%20bar%20%3E%201453501295%27%3B");
                responseHandler.readAll();
                assertEquals(400, responseHandler.getStatus());
                assertEquals(Request.RequestType.READ, responseHandler.getResponse().getRequestType());
            }
        }
    }

    @Test
    void testUnsupportedMethodsAreRejected() {
        try (var tester = new SearchHandlerTester()) {
            for (var method : SearchHandler.UNSUPPORTED_METHODS) {
                var responseHandler = tester.driver.sendRequest("http://localhost/search/?query=foo", method);
                String body = responseHandler.readAll();
                assertEquals(405, responseHandler.getStatus(), method.name());
                assertTrue(body.contains("Method '" + method + "' is not allowed"), body);
            }
            var responseHandler = tester.driver.sendRequest("http://localhost/search/?query=foo",
                                                            com.yahoo.jdisc.http.HttpRequest.Method.POST);
            responseHandler.readAll();
            assertEquals(200, responseHandler.getStatus());
        }
    }

    // Query handling takes a different code path when a query profile is active, so we test both paths.
    @Test
    void testInvalidQueryParamWithQueryProfile() throws Exception {
        try (var tester = new SearchHandlerTester()) {
            try (RequestHandlerTestDriver newDriver = tester.driverWithConfig("config_invalid_param")) {
                testInvalidQueryParam(newDriver);
            }
        }
    }

    @Test
    void testInvalidQueryParamWithoutQueryProfile() {
        try (var tester = new SearchHandlerTester()) {
            testInvalidQueryParam(tester.driver);
        }
    }

    private void testInvalidQueryParam(RequestHandlerTestDriver testDriver) {
        RequestHandlerTestDriver.MockResponseHandler responseHandler =
                testDriver.sendRequest("http://localhost/search/?query=status_code%3A0&hits=20&offset=-20");
        String response = responseHandler.readAll();
        assertEquals(400, responseHandler.getStatus());
        assertTrue(response.contains("offset"));
        assertTrue(response.contains("\"code\":" + com.yahoo.container.protect.Error.ILLEGAL_QUERY.code));

        // Illegal request property key should be handled as IllegalInputException, which will give
        // a 400 response saying this was an illegal query
        responseHandler = testDriver.sendRequest("http://localhost/search/?query=status_code%3A0&T.=20");
        response = responseHandler.readAll();
        assertEquals(400, responseHandler.getStatus());
        assertTrue(response.contains("\"code\":" + com.yahoo.container.protect.Error.ILLEGAL_QUERY.code));
    }

    @Test
    void testQueryProfileOnlyQueryParam() {
        try (var tester = new SearchHandlerTester()) {
            verifyQueryProfileOnlyResponse(sendQueryViaGet(tester.driver, "maxHits"), "maxHits");
            verifyQueryProfileOnlyResponse(sendQueryViaPost(tester.driver, "maxHits"), "maxHits");
            verifyQueryProfileOnlyResponse(sendQueryViaGet(tester.driver, "maxOffset"), "maxOffset");
            verifyQueryProfileOnlyResponse(sendQueryViaPost(tester.driver, "maxOffset"), "maxOffset");
            verifyQueryProfileOnlyResponse(sendQueryViaGet(tester.driver, "maxQueryItems"), "maxQueryItems");
            verifyQueryProfileOnlyResponse(sendQueryViaPost(tester.driver, "maxQueryItems"), "maxQueryItems");
        }
    }

    private RequestHandlerTestDriver.MockResponseHandler sendQueryViaGet(RequestHandlerTestDriver testDriver, String parameter) {
        return testDriver.sendRequest("http://localhost/search/?query=status_code%3A0&" + parameter + "=42");
    }

    private RequestHandlerTestDriver.MockResponseHandler sendQueryViaPost(RequestHandlerTestDriver testDriver, String parameter) {
        return testDriver.sendRequest("http://localhost/search/",
                com.yahoo.jdisc.http.HttpRequest.Method.POST,
                "{ \"query\": \"status_code:0\", \"" + parameter + "\": 42 }",
                "application/json");
    }

    private void verifyQueryProfileOnlyResponse(RequestHandlerTestDriver.MockResponseHandler responseHandler, String parameter) {
        String response = responseHandler.readAll();
        assertEquals(500, responseHandler.getStatus());
        assertTrue(response.contains(parameter + " must be specified in a query profile"));
        assertTrue(response.contains("\"code\":" + com.yahoo.container.protect.Error.UNSPECIFIED.code));
    }

    @Test
    void testResultStatus() {
        try (var tester = new SearchHandlerTester()) {
            assertEquals(200, tester.httpStatus(result().build()));
            assertEquals(200, tester.httpStatus(result().withHit().build()));
            assertEquals(200, tester.httpStatus(result().withGroups().build()));
            assertEquals(200, tester.httpStatus(result().withGroups().withHit().build()));

            assertEquals(500, tester.httpStatus(result().withError().build()));
            assertEquals(200, tester.httpStatus(result().withError().withHit().build()));
            assertEquals(200, tester.httpStatus(result().withError().withGroups().build()));
            assertEquals(200, tester.httpStatus(result().withError().withGroups().withHit().build()));
        }
    }

    @Test
    void testOverloadStatus() {
        var overloaded = ErrorMessage.createOverloaded("Too much load");
        try (var tester = new SearchHandlerTester()) {
            assertEquals(429, tester.httpStatus(result().withError(overloaded).build()));
            assertEquals(200, tester.httpStatus(result().withError(overloaded).withHit().build()),
                         "A partial result is returned");
        }
    }

    @Test
    void testWebServiceStatus() {
        try (var tester = new SearchHandlerTester()) {
            RequestHandlerTestDriver.MockResponseHandler responseHandler =
                    tester.sendRequest("http://localhost/search/?query=web_service_status_code");
            String response = responseHandler.readAll();
            assertEquals(406, responseHandler.getStatus());
            assertTrue(response.contains("\"code\":" + 406));
        }
    }

    @Test
    void testNormalResultImplicitDefaultRendering() {
        try (var tester = new SearchHandlerTester()) {
            tester.assertJsonResult("http://localhost?query=abc");
        }
    }

    @Test
    void testNormalResultExplicitDefaultRendering() {
        try (var tester = new SearchHandlerTester()) {
            tester.assertJsonResult("http://localhost?query=abc&format=default");
        }
    }

    @Test
    void testNormalResultXmlAliasRendering() {
        try (var tester = new SearchHandlerTester()) {
            tester.assertXmlResult("http://localhost?query=abc&format=xml");
        }
    }

    @Test
    void testNormalResultJsonAliasRendering() {
        try (var tester = new SearchHandlerTester()) {
            tester.assertJsonResult("http://localhost?query=abc&format=json");
        }
    }

    @Test
    void testNormalResultExplicitDefaultRenderingFullRendererName1() {
        try (var tester = new SearchHandlerTester()) {
            tester.assertXmlResult("http://localhost?query=abc&format=XmlRenderer");
        }
    }

    @Test
    void testNormalResultExplicitDefaultRenderingFullRendererName2() {
        try (var tester = new SearchHandlerTester()) {
            tester.assertJsonResult("http://localhost?query=abc&format=JsonRenderer");
        }
    }

    @Test
    void testFaultyHandlers() throws Exception {
        try (var tester = new SearchHandlerTester()) {
            tester.assertHandlerResponse(500, null, "NullReturning");
            tester.assertHandlerResponse(500, null, "NullReturningAsync");
            tester.assertHandlerResponse(500, null, "Throwing");
            tester.assertHandlerResponse(500, null, "ThrowingAsync");
        }
    }

    @Test
    void testForwardingHandlers() throws Exception {
        try (var tester = new SearchHandlerTester()) {
            tester.assertHandlerResponse(200, SearchHandlerTester.jsonResult, "ForwardingAsync");

            // Fails because we are forwarding from a sync to an async handler -
            // the sync handler will respond with status 500 because the async one has not produced a response yet.
            // Disabled because this fails due to a race and is therefore unstable
            // assertHandlerResponse(500, null, "Forwarding");
        }
    }

    @Test
    void testWarmup() {
        try (var tester = new SearchHandlerTester()) {
            String result = tester.sendRequest("http://localhost?getCount=true").readAll();
            assertEquals("{\"root\":{\"id\":\"toplevel\",\"relevance\":1.0,\"fields\":{\"totalCount\":0},\"children\":[{\"id\":\"countHit\",\"relevance\":1.0,\"fields\":{\"count\":1}}]}}",
                         result,
                         "Warmup by default");
        }
    }

    @Test
    void testWarmupDisabled() {
        try (var tester = new SearchHandlerTester("noWarmup")) {
            String result = tester.sendRequest("http://localhost?getCount=true").readAll();
            assertEquals("{\"root\":{\"id\":\"toplevel\",\"relevance\":1.0,\"fields\":{\"totalCount\":0},\"children\":[{\"id\":\"countHit\",\"relevance\":1.0,\"fields\":{\"count\":0}}]}}",
                         result,
                         "Warmup configured off");
        }
    }

    @Test
    void testAcceptHeaderCborSelectsCborRenderer() {
        try (var tester = new SearchHandlerTester()) {
            var request = tester.driver.createRequest("http://localhost?query=abc", com.yahoo.jdisc.http.HttpRequest.Method.GET);
            request.headers().put("Accept", "application/cbor");
            var response = tester.driver.sendRequest(request, "");
            response.readAll();
            assertEquals(200, response.getStatus());
            assertEquals("application/cbor", response.getResponse().headers().getFirst("Content-Type").split(";")[0]);
        }
    }

    @Test
    void testAcceptHeaderJsonSelectsJsonRenderer() {
        try (var tester = new SearchHandlerTester()) {
            var request = tester.driver.createRequest("http://localhost?query=abc", com.yahoo.jdisc.http.HttpRequest.Method.GET);
            request.headers().put("Accept", "application/json");
            var response = tester.driver.sendRequest(request, "");
            response.readAll();
            assertEquals(200, response.getStatus());
            assertEquals("application/json", response.getResponse().headers().getFirst("Content-Type").split(";")[0]);
        }
    }

    @Test
    void testFormatParameterOverridesAcceptHeader() {
        try (var tester = new SearchHandlerTester()) {
            // format=json should override Accept: application/cbor
            var request = tester.driver.createRequest("http://localhost?query=abc&format=json", com.yahoo.jdisc.http.HttpRequest.Method.GET);
            request.headers().put("Accept", "application/cbor");
            var response = tester.driver.sendRequest(request, "");
            response.readAll();
            assertEquals(200, response.getStatus());
            assertEquals("application/json", response.getResponse().headers().getFirst("Content-Type").split(";")[0]);
        }
    }

    @Test
    void testNoAcceptHeaderDefaultsToJson() {
        try (var tester = new SearchHandlerTester()) {
            var response = tester.sendRequest("http://localhost?query=abc");
            response.readAll();
            assertEquals(200, response.getStatus());
            assertEquals("application/json", response.getResponse().headers().getFirst("Content-Type").split(";")[0]);
        }
    }

    @Test
    void testMalformedAcceptHeaderDefaultsToJson() {
        try (var tester = new SearchHandlerTester()) {
            var request = tester.driver.createRequest("http://localhost?query=abc", com.yahoo.jdisc.http.HttpRequest.Method.GET);
            request.headers().put("Accept", "malformed/missing/subtype");
            var response = tester.driver.sendRequest(request, "");
            response.readAll();
            assertEquals(200, response.getStatus());
            assertEquals("application/json", response.getResponse().headers().getFirst("Content-Type").split(";")[0]);
        }
    }

    @Test
    void testCborWithJsonCallbackReturnsErrorInBody() {
        // CBOR and JSONP (jsoncallback) are incompatible - JSONP wraps response in JavaScript which corrupts binary CBOR.
        // Response contains an error message explaining the problem. The detailed error content is verified in
        // JsonRendererTestCase.testCborRendererReturnsErrorForJsonCallback; here we just verify we get a CBOR response.
        try (var tester = new SearchHandlerTester()) {
            var request = tester.driver.createRequest("http://localhost?query=abc&jsoncallback=foo", com.yahoo.jdisc.http.HttpRequest.Method.GET);
            request.headers().put("Accept", "application/cbor");
            var response = tester.driver.sendRequest(request, "");
            String body = response.readAll();
            assertEquals(200, response.getStatus());
            assertEquals("application/cbor", response.getResponse().headers().getFirst("Content-Type").split(";")[0]);
            assertTrue(body.length() > 0, "Response should not be empty");
        }
    }

    @Test
    void testEmbedderTimeoutReturnsTimeout() {
        assertEquals(504, statusWithFailingEmbedder(new TimeoutException("Timed out")));
    }

    @Test
    void testEmbedderOverloadReturnsTooManyRequests() {
        assertEquals(429, statusWithFailingEmbedder(new OverloadException("Overloaded")));
    }

    private static int statusWithFailingEmbedder(RuntimeException failure) {
        var schemaInfo = new SchemaInfo(List.of(new Schema.Builder("test")
                                                        .add(new RankProfile.Builder("default")
                                                                     .addInput("query(q)", RankProfile.InputType.fromSpec("tensor<float>(x[2])"))
                                                                     .build())
                                                        .build()),
                                        List.of(new Cluster.Builder("test").addSchema("test").build()));
        var executionFactory = new ExecutionFactory(new ChainsConfig.Builder().build(),
                                                    new IndexInfoConfig.Builder().build(),
                                                    schemaInfo,
                                                    new QrSearchersConfig.Builder().build(),
                                                    new ComponentRegistry<>(),
                                                    new SpecialtokensConfig.Builder().build(),
                                                    new SimpleLinguistics(),
                                                    new ComponentRegistry<>(),
                                                    null);
        var embedders = new ComponentRegistry<Embedder>();
        embedders.register(ComponentId.fromString("failing"), new FailingEmbedder(failure));
        embedders.freeze();
        var searchHandler = new SearchHandler(new MockMetric(),
                                              () -> Runnable::run,
                                              CompiledQueryProfileRegistry.empty,
                                              new ContainerHttpConfig.Builder().warmup(false).build(),
                                              embedders,
                                              executionFactory,
                                              ZoneInfo.defaultInfo());
        try {
            var response = searchHandler.handle(HttpRequest.createTestRequest("/search/?" +
                                                                              URLEncoder.encode("input.query(q)", StandardCharsets.UTF_8) + "=" +
                                                                              URLEncoder.encode("embed(text)", StandardCharsets.UTF_8),
                                                                              com.yahoo.jdisc.http.HttpRequest.Method.GET));
            return response.getStatus();
        }
        finally {
            executionFactory.deconstruct();
        }
    }

    private record FailingEmbedder(RuntimeException failure) implements Embedder {

        @Override
        public List<Integer> embed(String text, Context context) { throw failure; }

        @Override
        public Tensor embed(String text, Context context, TensorType tensorType) { throw failure; }

    }

    /** Referenced from config */
    public static class TestSearcher extends Searcher {

        @Override
        public Result search(Query query, Execution execution) {
            Result result = execution.search(query);
            Hit hit = new Hit("testHit");
            hit.setField("uri", "testHit");
            result.hits().add(hit);

            if (query.getModel().getQueryString().contains("web_service_status_code"))
                result.hits().addError(new ErrorMessage(406, "Test web service code"));

            return result;
        }

    }

    /** Referenced from config */
    public static class QueryCountingSearcher extends Searcher {

        private int queryCount = 0;

        @Override
        public Result search(Query query, Execution execution) {
            if (query.properties().getBoolean("getCount")) {
                Result result = new Result(query);
                Hit hit = new Hit("countHit");
                hit.setField("count", queryCount);
                result.hits().add(hit);
                return result;
            }
            else {
                queryCount++;
                return execution.search(query);
            }
        }

    }

    /** Referenced from config */
    public static class ClassLoadingErrorSearcher extends Searcher {

        @Override
        public Result search(Query query, Execution execution) {
            throw new NoClassDefFoundError(); // Simulate typical OSGi problem
        }

    }

    /** Referenced from config */
    public static class ExceptionInPluginSearcher extends Searcher {

        @Override
        public Result search(Query query, Execution execution) {
            Result result = execution.search(query);
            try {
                result.hits().add(null); // Trigger NullPointerException
            } catch (NullPointerException e) {
                throw new RuntimeException("Message", e);
            }
            return result;
        }

    }

    /** Referenced from config */
    public static class TimeoutThrowingSearcher extends Searcher {

        @Override
        public Result search(Query query, Execution execution) { throw new TimeoutException("Timed out"); }

    }

    /** Referenced from config */
    public static class OverloadThrowingSearcher extends Searcher {

        @Override
        public Result search(Query query, Execution execution) { throw new OverloadException("Overloaded"); }

    }

    /** Referenced from config */
    public static class HelloWorldSearcher extends Searcher {

        @Override
        public Result search(Query query, Execution execution) {
            Result result = execution.search(query);
            result.hits().add(new Hit("HelloWorld"));
            return result;
        }

    }

    /** Referenced from config */
    public static class EchoingQuerySearcher extends Searcher {

        @Override
        public Result search(Query query, Execution execution) {
            Result result = execution.search(query);
            Hit hit = new Hit("Query");
            hit.setField("query", query.yqlRepresentation());
            result.hits().add(hit);
            return result;
        }

    }

    /** Referenced from config */
    public static class ForwardingHandler extends ThreadedHttpRequestHandler {

        private final SearchHandler searchHandler;

        public ForwardingHandler(SearchHandler searchHandler) {
            super(Executors.newSingleThreadExecutor(), null, false);
            this.searchHandler = searchHandler;
        }

        @Override
        public HttpResponse handle(HttpRequest httpRequest) {
            try {
                HttpRequest forwardRequest =
                        new HttpRequest.Builder(httpRequest).uri(new URI("http://localhost/search/?query=test")).createDirectRequest();
                return searchHandler.handle(forwardRequest);
            }
            catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

    }

    /** Referenced from config */
    public static class ForwardingAsyncHandler extends ThreadedHttpRequestHandler {

        private final SearchHandler searchHandler;

        public ForwardingAsyncHandler(SearchHandler searchHandler) {
            super(Executors.newSingleThreadExecutor(), null, true);
            this.searchHandler = searchHandler;
        }

        @Override
        public HttpResponse handle(HttpRequest httpRequest) {
            try {
                HttpRequest forwardRequest =
                        new HttpRequest.Builder(httpRequest).uri(new URI("http://localhost/search/?query=test")).createDirectRequest();
                return searchHandler.handle(forwardRequest);
            }
            catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

    }

    /** Referenced from config */
    public static class NullReturningHandler extends ThreadedHttpRequestHandler {

        public NullReturningHandler() {
            super(Executors.newSingleThreadExecutor(), null, false);
        }

        @Override
        public HttpResponse handle(HttpRequest httpRequest) {
            return null;
        }

    }

    /** Referenced from config */
    public static class NullReturningAsyncHandler extends ThreadedHttpRequestHandler {

        public NullReturningAsyncHandler() {
            super(Executors.newSingleThreadExecutor(), null, true);
        }

        @Override
        public HttpResponse handle(HttpRequest httpRequest) {
            return null;
        }

    }

    /** Referenced from config */
    public static class ThrowingHandler extends ThreadedHttpRequestHandler {

        public ThrowingHandler() {
            super(Executors.newSingleThreadExecutor(), null, false);
        }

        @Override
        public HttpResponse handle(HttpRequest httpRequest) {
            throw new RuntimeException();
        }

    }

    /** Referenced from config */
    public static class ThrowingAsyncHandler extends ThreadedHttpRequestHandler {

        public ThrowingAsyncHandler() {
            super(Executors.newSingleThreadExecutor(), null, true);
        }

        @Override
        public HttpResponse handle(HttpRequest httpRequest) {
            throw new RuntimeException();
        }

    }

    private ResultBuilder result() { return new ResultBuilder(); }

    private static class ResultBuilder {

        Result result = new Result(new Query());

        public ResultBuilder withHit() {
            result.hits().add(new Hit("regularHit:1"));
            return this;
        }

        public ResultBuilder withGroups() {
            result.hits().add(new Group(new RootId(1), new Relevance(1.0), result.getQuery()));
            return this;
        }

        public ResultBuilder withError() {
            return withError(ErrorMessage.createUnspecifiedError("Test error"));
        }

        public ResultBuilder withError(ErrorMessage error) {
            result.hits().addError(error);
            return this;
        }

        public Result build() { return result; }

    }

}
