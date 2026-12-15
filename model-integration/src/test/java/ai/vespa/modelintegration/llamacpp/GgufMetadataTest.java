// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.modelintegration.llamacpp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author ingridhabrekke
 */
class GgufMetadataTest {

    private static final String CHAT_TEMPLATE = "tokenizer.chat_template";

    @TempDir
    Path tempDir;

    @Test
    void reads_a_string_value_after_values_of_other_types() throws IOException {
        var file = tempDir.resolve("with-template.gguf");
        Files.write(file, new GgufWriter(3, 7).string("general.architecture", "qwen3")
                                              .uint32("qwen3.context_length", 32768)
                                              .float32("qwen3.rope.freq_base", 1000000f)
                                              .bool("tokenizer.ggml.add_bos_token", false)
                                              .stringArray("tokenizer.ggml.tokens", "!", "\"", "<|im_start|>")
                                              .int32Array("tokenizer.ggml.token_type", 1, 1, 3)
                                              .string(CHAT_TEMPLATE, "{{ messages[0].content }}")
                                              .bytes());

        assertEquals(Optional.of("{{ messages[0].content }}"), GgufMetadata.stringValue(file, CHAT_TEMPLATE));
        assertEquals(Optional.of("qwen3"), GgufMetadata.stringValue(file, "general.architecture"));
        // Version 2 has the same layout
        var version2 = tempDir.resolve("without-template.gguf");
        Files.write(version2, new GgufWriter(2, 1).stringArray("tokenizer.ggml.tokens", "<pad>", "<bos>").bytes());
        assertEquals(Optional.empty(), GgufMetadata.stringValue(version2, CHAT_TEMPLATE));
    }

    @Test
    void invalid_files_and_values_fail() throws IOException {
        var intTemplate = tempDir.resolve("int-template.gguf");
        Files.write(intTemplate, new GgufWriter(3, 1).uint32(CHAT_TEMPLATE, 1).bytes());
        assertThrows(IllegalArgumentException.class, () -> GgufMetadata.stringValue(intTemplate, CHAT_TEMPLATE));

        var notGguf = tempDir.resolve("model.onnx");
        Files.writeString(notGguf, "not a GGUF file at all");
        assertThrows(IllegalArgumentException.class, () -> GgufMetadata.stringValue(notGguf, CHAT_TEMPLATE));

        var complete = new GgufWriter(3, 1).string(CHAT_TEMPLATE, "{{ messages[0].content }}").bytes();
        var truncated = tempDir.resolve("truncated.gguf");
        Files.write(truncated, java.util.Arrays.copyOf(complete, complete.length - 5));
        assertThrows(IOException.class, () -> GgufMetadata.stringValue(truncated, CHAT_TEMPLATE));
    }

    @Test
    void reads_a_real_model() throws IOException {
        var model = Path.of("src/test/models/llm/tinyllm.gguf");

        assertEquals(Optional.of("llama"), GgufMetadata.stringValue(model, "general.name"));
        assertEquals(Optional.empty(), GgufMetadata.stringValue(model, CHAT_TEMPLATE));
    }

    /** Writes the header of a GGUF file with metadata and no tensors. */
    private static class GgufWriter {

        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        GgufWriter(int version, long keyValueCount) {
            out.writeBytes("GGUF".getBytes(StandardCharsets.US_ASCII));
            out.writeBytes(little(4).putInt(version).array());
            out.writeBytes(little(8).putLong(0).array());
            out.writeBytes(little(8).putLong(keyValueCount).array());
        }

        GgufWriter string(String key, String value) { key(key, 8); rawString(value); return this; }
        GgufWriter uint32(String key, int value) { key(key, 4); out.writeBytes(little(4).putInt(value).array()); return this; }
        GgufWriter float32(String key, float value) { key(key, 6); out.writeBytes(little(4).putFloat(value).array()); return this; }
        GgufWriter bool(String key, boolean value) { key(key, 7); out.write(value ? 1 : 0); return this; }

        GgufWriter stringArray(String key, String... values) {
            key(key, 9);
            out.writeBytes(little(4).putInt(8).array());
            out.writeBytes(little(8).putLong(values.length).array());
            for (var value : values) rawString(value);
            return this;
        }

        GgufWriter int32Array(String key, int... values) {
            key(key, 9);
            out.writeBytes(little(4).putInt(5).array());
            out.writeBytes(little(8).putLong(values.length).array());
            for (var value : values) out.writeBytes(little(4).putInt(value).array());
            return this;
        }

        byte[] bytes() { return out.toByteArray(); }

        private void key(String key, int type) {
            rawString(key);
            out.writeBytes(little(4).putInt(type).array());
        }

        private void rawString(String value) {
            var bytes = value.getBytes(StandardCharsets.UTF_8);
            out.writeBytes(little(8).putLong(bytes.length).array());
            out.writeBytes(bytes);
        }

        private static ByteBuffer little(int size) { return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN); }

    }

}
