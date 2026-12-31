// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.triton;

import ai.vespa.llm.clients.TritonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.process.InvalidInputException;
import com.yahoo.language.process.OverloadException;
import com.yahoo.language.process.TimeoutException;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Client of Triton's OpenAI-compatible frontend, for llama.cpp models.
 * Model management goes through {@link TritonModelRepositoryClient}.
 *
 * @author ingridhabrekke
 * @author glebashnik
 */
class TritonLlamacppClient implements AutoCloseable {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final String endpoint;
    private final Duration defaultTimeout;
    private final OkHttpClient httpClient;

    TritonLlamacppClient(TritonConfig config) {
        this(config.llamacppEndpoint(), Duration.ofMillis(config.timeout()));
    }

    TritonLlamacppClient(String endpoint, Duration defaultTimeout) {
        this.endpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.defaultTimeout = defaultTimeout;
        // Each call sets its own deadline; the client's timeouts would otherwise cut long calls short.
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(10))
                .readTimeout(Duration.ZERO)
                .writeTimeout(Duration.ZERO)
                .build();
    }

    float[] embed(String modelName, String text, Optional<Instant> deadline) {
        var response = post("/v1/embeddings", Map.of("model", modelName, "input", new String[] { text }), deadline);
        return embeddingOf(response, modelName);
    }

    /**
     * Returns the model's embedding of a text, an image and a text, as one input in llama-server's multimodal format.
     * llama-server applies no template, so the model reads them in this order.
     * This method leaves out an empty text.
     */
    float[] embed(String modelName, String textBefore, Embedder.Image image, String textAfter, Optional<Instant> deadline) {
        var input = multimodalInput(textBefore, image, textAfter);
        var response = post("/v1/embeddings", Map.of("model", modelName, "input", input), deadline);
        return embeddingOf(response, modelName);
    }

    /** Returns the embedding of each token of the text, which llama-server does not normalize. */
    float[][] embedTokens(String modelName, String text, Optional<Instant> deadline) {
        // llama-server rejects a model without pooling on the OpenAI route /v1/embeddings
        var response = post("/embeddings", Map.of("model", modelName, "input", new String[] { text }), deadline);
        return tokenEmbeddingsOf(response, modelName);
    }

    /** Returns the embedding of each token of a text, an image and a text, as one input in this order. */
    float[][] embedTokens(String modelName, String textBefore, Embedder.Image image, String textAfter, Optional<Instant> deadline) {
        var input = multimodalInput(textBefore, image, textAfter);
        var response = post("/embeddings", Map.of("model", modelName, "input", input), deadline);
        return tokenEmbeddingsOf(response, modelName);
    }

    private static List<Map<String, Object>> multimodalInput(String textBefore, Embedder.Image image, String textAfter) {
        var content = new ArrayList<Map<String, Object>>();
        if ( ! textBefore.isEmpty()) content.add(Map.of("type", "text", "text", textBefore));
        content.add(Map.of("type", "image_url", "image_url", Map.of("url", image.dataUrl())));
        if ( ! textAfter.isEmpty()) content.add(Map.of("type", "text", "text", textAfter));
        return List.of(Map.of("content", content));
    }

    private static float[] embeddingOf(JsonNode response, String modelName) {
        var embedding = response.path("data").path(0).path("embedding");
        if ( ! embedding.isArray())
            throw new TritonException("No embedding in the response of model " + modelName + ": " + response);
        return toFloats(embedding);
    }

    private static float[][] tokenEmbeddingsOf(JsonNode response, String modelName) {
        // The response of /embeddings is the array of embeddings itself, while /v1/embeddings has the array in "data"
        var embeddings = response.path(0).path("embedding");
        if ( ! embeddings.path(0).isArray())
            throw new TritonException("No token embeddings in the response of model " + modelName + ": " + response);

        var result = new float[embeddings.size()][];
        for (int i = 0; i < result.length; i++)
            result[i] = toFloats(embeddings.get(i));
        return result;
    }

    private static float[] toFloats(JsonNode array) {
        var result = new float[array.size()];
        for (int i = 0; i < result.length; i++)
            result[i] = (float) array.get(i).asDouble();
        return result;
    }

    /**
     * Returns the model's chat template applied to a system message and a user message,
     * followed by the generation prompt of the chat template, as llama-server's /apply-template gives it.
     */
    String applyChatTemplate(String modelName, Optional<String> systemMessage, String userMessage, Optional<Instant> deadline) {
        var messages = new ArrayList<Map<String, String>>();
        systemMessage.ifPresent(message -> messages.add(Map.of("role", "system", "content", message)));
        messages.add(Map.of("role", "user", "content", userMessage));
        var response = post("/apply-template", Map.of("model", modelName, "messages", messages), deadline);
        var prompt = response.path("prompt");
        if ( ! prompt.isTextual())
            throw new TritonException("No prompt in the response of model " + modelName + ": " + response);
        return prompt.asText();
    }

    /** Returns the model's token ids of the text, without special tokens. */
    int[] tokenize(String modelName, String text, Optional<Instant> deadline) {
        // Triton's frontend routes the request by the model name.
        var response = post("/tokenize", Map.of("model", modelName, "content", text, "add_special", false), deadline);
        var tokens = response.path("tokens");
        if ( ! tokens.isArray())
            throw new TritonException("No tokens in the response of model " + modelName + ": " + response);
        var result = new int[tokens.size()];
        for (int i = 0; i < result.length; i++)
            result[i] = tokens.get(i).asInt();
        return result;
    }

    String detokenize(String modelName, int[] tokens, Optional<Instant> deadline) {
        var response = post("/detokenize", Map.of("model", modelName, "tokens", tokens), deadline);
        var content = response.path("content");
        if ( ! content.isTextual())
            throw new TritonException("No content in the response of model " + modelName + ": " + response);
        return content.asText();
    }

    /**
     * Posts the body as JSON and returns the response.
     *
     * @throws InvalidInputException if llama.cpp rejects the input, e.g. because it is longer than the context
     * @throws TimeoutException if the deadline passes
     * @throws OverloadException if Triton is loading or restarting the model, which is temporary
     * @throws TritonException on any other failure, e.g. a model that Triton has not loaded
     */
    private JsonNode post(String path, Map<String, Object> body, Optional<Instant> deadline) {
        var effectiveTimeout = deadline.map(d -> Duration.between(Instant.now(), d)).orElse(defaultTimeout);
        if (effectiveTimeout.toMillis() <= 0)
            throw new TimeoutException("Request deadline exceeded before request to " + path);

        var request = new Request.Builder()
                .url(endpoint + path)
                .post(RequestBody.create(toJson(body), JSON))
                .build();
        var call = httpClient.newCall(request);
        var timeoutMillis = effectiveTimeout.toMillis();
        call.timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS);
        var startNanos = System.nanoTime();

        try (var response = call.execute()) {
            var responseBody = response.body() != null ? response.body().string() : "";
            if (response.isSuccessful()) return objectMapper.readTree(responseBody);
            // 503: Triton is loading or restarting the model.
            // 400 with {"error": {"message": ...}}: llama.cpp rejects the input.
            // 500 with {"error": {"message": ...}}: llama.cpp also reports some invalid inputs as server errors,
            // see isInvalidInputMessage.
            // 400 with {"detail": ...}: Triton's own error, e.g. an unknown model.
            if (response.code() == 503)
                throw new OverloadException("llama.cpp in Triton is unavailable, e.g. while loading or restarting the model: " + responseBody);
            var message = llamacppErrorMessage(responseBody);
            if (message.isPresent() &&
                (response.code() == 400 || (response.code() == 500 && isInvalidInputMessage(message.get()))))
                throw new InvalidInputException("llama.cpp in Triton rejected the input: " + message.get());
            throw new TritonException(
                    "Request to " + path + " failed with status " + response.code() + ": " + responseBody);
        } catch (InterruptedIOException e) {
            // OkHttp throws this when the call timeout passes, and also on a connect timeout or an interrupt.
            if (System.nanoTime() - startNanos >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis))
                throw new TimeoutException("Request to " + path + " timed out after " + timeoutMillis + " ms", e);
            throw new TritonException("Request to " + path + " failed: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new TritonException("Request to " + path + " failed: " + e.getMessage(), e);
        }
    }

    private static String toJson(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to serialize request", e);
        }
    }

    private static Optional<String> llamacppErrorMessage(String body) {
        try {
            var message = objectMapper.readTree(body).path("error").path("message");
            return message.isTextual() ? Optional.of(message.asText()) : Optional.empty();
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /**
     * Returns whether llama.cpp's message of a 500 response is about the input.
     * llama-server reports an input longer than a physical batch, and an image it cannot decode, as server errors.
     */
    static boolean isInvalidInputMessage(String llamacppMessage) {
        return llamacppMessage.contains("too large to process") || llamacppMessage.contains("Failed to load image");
    }

    @Override
    public void close() {
        httpClient.dispatcher().executorService().shutdown();
        httpClient.connectionPool().evictAll();
    }

}
