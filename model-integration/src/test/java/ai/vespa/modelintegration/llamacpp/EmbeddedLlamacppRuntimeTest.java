// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.modelintegration.llamacpp;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the llama.cpp arguments that EmbeddedLlamacppRuntime gives its models, without loading a model.
 *
 * @author glebashnik
 */
class EmbeddedLlamacppRuntimeTest {

    private static final String MODEL_PATH = "model.gguf";

    @Test
    void default_gpu_layers_leave_the_gpu_offload_to_llama_cpp() {
        var arguments = argumentsOf(-1);
        assertFalse(arguments.contains("--gpu-layers"), arguments.toString());
    }

    @Test
    void zero_gpu_layers_put_no_layers_on_a_gpu() {
        assertEquals("0", gpuLayersOf(argumentsOf(0)));
    }

    @Test
    void gpu_layers_cap_the_layers_on_a_gpu() {
        assertEquals("99", gpuLayersOf(argumentsOf(99)));
    }

    @Test
    void pooling_is_passed_to_llama_cpp() {
        for (var pooling : LlamacppOptions.Pooling.values()) {
            var arguments = argumentsOf(-1, Optional.of(pooling));
            int index = arguments.indexOf("--pooling");
            assertTrue(index >= 0, "No --pooling in " + arguments);
            assertEquals(pooling.name().toLowerCase(), arguments.get(index + 1));
        }
    }

    @Test
    void unset_pooling_leaves_it_to_the_model() {
        var arguments = argumentsOf(-1);
        assertFalse(arguments.contains("--pooling"), arguments.toString());
    }

    @Test
    void all_llama_cpp_errors_for_too_long_input_are_recognized() {
        assertTrue(EmbeddedLlamacppRuntime.isInputTooLarge(
                "request (753 tokens) exceeds the available context size (512 tokens), try increasing it"));
        assertTrue(EmbeddedLlamacppRuntime.isInputTooLarge(
                "input (753 tokens) is too large to process. increase the physical batch size (current batch size: 512)"));
        assertTrue(EmbeddedLlamacppRuntime.isInputTooLarge(
                "input (1002 tokens) is larger than the max context size (128 tokens). skipping"));
        assertFalse(EmbeddedLlamacppRuntime.isInputTooLarge("Context size has been exceeded."));
        assertFalse(EmbeddedLlamacppRuntime.isInputTooLarge("Compute error."));
        assertFalse(EmbeddedLlamacppRuntime.isInputTooLarge(null));
    }

    private static List<String> argumentsOf(int gpuLayers) {
        return argumentsOf(gpuLayers, Optional.empty());
    }

    private static List<String> argumentsOf(int gpuLayers, Optional<LlamacppOptions.Pooling> pooling) {
        var options = new LlamacppOptions(1, 0, -1, -1, gpuLayers, pooling, -1, 0, 0, false);
        return List.of(EmbeddedLlamacppRuntime.modelParameters(MODEL_PATH, options).toArray());
    }

    private static String gpuLayersOf(List<String> arguments) {
        int index = arguments.indexOf("--gpu-layers");
        assertTrue(index >= 0, "No --gpu-layers in " + arguments);
        return arguments.get(index + 1);
    }

}
