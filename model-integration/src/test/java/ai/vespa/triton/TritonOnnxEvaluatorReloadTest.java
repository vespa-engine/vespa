// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.triton;

import com.yahoo.tensor.Tensor;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests after which errors {@link TritonOnnxEvaluator} loads a model in Triton again and retries the inference request.
 *
 * @author glebashnik
 */
class TritonOnnxEvaluatorReloadTest {

    private static final String MODEL = "model_abc";
    private static final Map<String, Tensor> INPUTS = Map.of("x", Tensor.from("tensor<float>(d0[1]):[1]"));
    private static final Map<String, Tensor> OUTPUTS = Map.of("y", Tensor.from("tensor<float>(d0[1]):[2]"));
    private static final Optional<Instant> NO_DEADLINE = Optional.empty();

    // Messages of Triton 26.11 with ONNX Runtime 1.31.0, shortened.
    // The last message is not from Triton, but follows the format in ONNX Runtime's cuda_call.cc.
    private static final List<String> OUT_OF_MEMORY_MESSAGES = List.of(
            "INTERNAL: onnx runtime error 1: Non-zero status code returned while running MatMul node. Name:'' " +
            "Status Message: Failed to allocate memory for requested buffer of size 1073741824",
            "INTERNAL: onnx runtime error 1: Non-zero status code returned while running MatMul node. Name:'' " +
            "Status Message: Available memory of 1048576 is smaller than requested bytes of 1073741824",
            "INTERNAL: onnx runtime error 6: Non-zero status code returned while running MatMul node. Name:'' " +
            "Status Message: std::bad_alloc",
            "INTERNAL: onnx runtime error 1: CUBLAS failure 3: the resource allocation failed ; GPU=0 ; " +
            "expr=cublasCreate(&cublas_handle_);",
            "INTERNAL: onnx runtime error 1: CUDA failure 2: out of memory ; GPU=0 ;");

    private static final List<String> OTHER_MESSAGES = List.of(
            "NOT_FOUND: Request for unknown model: 'model_abc' is not found",
            "UNAVAILABLE: io exception",
            "INTERNAL: onnx runtime error 2: Non-zero status code returned while running Gather node. " +
            "Name:'/positions/Gather' Status Message: indices element out of data bounds, idx=512 must be within the " +
            "inclusive range [-512,511]");

    private final TritonOnnxClient onnxClient = mock(TritonOnnxClient.class);
    private final TritonModelRepositoryClient repositoryClient = mock(TritonModelRepositoryClient.class);

    @Test
    void request_that_runs_out_of_memory_is_retried_once_without_a_reload() {
        for (var message : OUT_OF_MEMORY_MESSAGES) {
            reset(onnxClient);
            var failure = failure(message);
            assertTrue(TritonOnnxClient.isOutOfMemory(failure), message);
            when(onnxClient.evaluate(any(), any(), any(), anyDeadline())).thenThrow(failure);

            var evaluator = evaluator();
            assertEquals(failure, assertThrows(TritonException.class, () -> evaluator.evaluate(INPUTS, NO_DEADLINE)));

            verify(onnxClient, times(2)).evaluate(any(), any(), any(), anyDeadline());
        }

        verify(repositoryClient, never()).loadUntilModelReady(any());
    }

    @Test
    void request_that_fails_with_another_error_is_retried_after_reload() {
        for (var message : OTHER_MESSAGES) {
            var failure = failure(message);
            assertFalse(TritonOnnxClient.isOutOfMemory(failure), message);
            when(onnxClient.evaluate(any(), any(), any(), eq(NO_DEADLINE))).thenThrow(failure).thenReturn(OUTPUTS);

            assertEquals(OUTPUTS, evaluator().evaluate(INPUTS, NO_DEADLINE));
        }

        verify(repositoryClient, times(OTHER_MESSAGES.size())).loadUntilModelReady(MODEL);
    }

    // Selects the overload of evaluate() with a deadline.
    private static Optional<Instant> anyDeadline() { return any(); }

    private static TritonException failure(String message) {
        return new TritonException("Failed to evaluate model", new RuntimeException(message));
    }

    private TritonOnnxEvaluator evaluator() {
        return new TritonOnnxEvaluator(MODEL, () -> {}, onnxClient, repositoryClient, true, Optional.empty(),
                                       new TritonOnnxOutOfMemoryRecovery());
    }

}
