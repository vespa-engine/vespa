// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * @author glebashnik
 */
class GgufMetadataTest {

    @Test
    void reads_the_metadata_of_a_model_with_grouped_query_attention() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "qwen3")
                .string("general.name", "Qwen3 Embedding 0.6b")
                .uint32("qwen3.block_count", 28)
                .uint32("qwen3.context_length", 32768)
                .uint32("qwen3.embedding_length", 1024)
                .float32("qwen3.rope.freq_base", 1000000)
                .uint32("qwen3.attention.head_count", 16)
                .uint32("qwen3.attention.head_count_kv", 8)
                .uint32("qwen3.attention.key_length", 128)
                .uint32("qwen3.attention.value_length", 128)
                .string("tokenizer.ggml.model", "gpt2")
                .tokens(151669);

        // For this model with a context of 32768 tokens, llama.cpp reports a KV cache of 3584 MiB in f16.
        // That is 57344 elements per token.
        assertEquals(Optional.of(new GgufMetadata("qwen3", 32768, 28 * 8 * (128 + 128), 151669)), file.read());
    }

    @Test
    void key_and_value_lengths_default_to_the_embedding_length_divided_by_the_number_of_heads() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "nomic-bert")
                .uint32("nomic-bert.block_count", 12)
                .uint32("nomic-bert.context_length", 2048)
                .uint32("nomic-bert.embedding_length", 768)
                .uint32("nomic-bert.attention.head_count", 12)
                .bool("nomic-bert.attention.causal", false)
                .tokens(30522);

        assertEquals(Optional.of(new GgufMetadata("nomic-bert", 2048, 12 * 12 * (64 + 64), 30522)), file.read());
    }

    @Test
    void reads_the_number_of_key_value_heads_of_each_layer() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "hybrid")
                .uint32("hybrid.block_count", 4)
                .uint64("hybrid.context_length", 8192)
                .uint32("hybrid.embedding_length", 256)
                .int32Array("hybrid.attention.head_count", 4, 4, 4, 4)
                .int32Array("hybrid.attention.head_count_kv", 2, 0, 0, 2)
                .tokens(1000);

        assertEquals(Optional.of(new GgufMetadata("hybrid", 8192, (2 + 2) * (64 + 64), 1000)), file.read());
    }

    @Test
    void a_model_without_attention_heads_has_no_key_value_elements() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "mamba")
                .uint32("mamba.block_count", 24)
                .uint32("mamba.context_length", 1048576)
                .uint32("mamba.embedding_length", 768)
                .uint32("mamba.attention.head_count", 0)
                .tokens(50280);

        assertEquals(Optional.of(new GgufMetadata("mamba", 1048576, 0, 50280)), file.read());
    }

    @Test
    void skips_strings_and_arrays_before_the_tokens() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .stringArray("general.tags", "text-generation", "embedding")
                .uint32("llama.block_count", 16)
                .uint32("llama.context_length", 131072)
                .uint32("llama.embedding_length", 2048)
                .uint32("llama.attention.head_count", 32)
                .uint32("llama.attention.head_count_kv", 8)
                .uint32("llama.attention.key_length", 64)
                .uint32("llama.attention.value_length", 64)
                .float32Array("llama.unknown_floats", 10000)
                .tokens(128256);

        assertEquals(Optional.of(new GgufMetadata("llama", 131072, 16 * 8 * (64 + 64), 128256)), file.read());
    }

    @Test
    void stops_at_the_tokens_so_that_the_rest_of_the_file_is_not_needed() throws IOException {
        var bytes = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .uint32("llama.embedding_length", 64)
                .uint32("llama.attention.head_count", 4)
                .tokens(32000)
                .bytes();

        // The bytes end after the array header of the tokens, but the header of the file announces more key-value pairs.
        // So only a reader which stops at the tokens returns the metadata.
        assertEquals(Optional.of(new GgufMetadata("llama", 4096, 2 * 4 * (16 + 16), 32000)),
                     GgufMetadata.read(new ByteArrayInputStream(bytes)));
    }

    @Test
    void metadata_without_tokens_has_a_vocabulary_size_of_0() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .uint32("llama.embedding_length", 64)
                .uint32("llama.attention.head_count", 4)
                .end();

        assertEquals(Optional.of(new GgufMetadata("llama", 4096, 2 * 4 * (16 + 16), 0)), file.read());
    }

    @Test
    void metadata_without_the_context_length_is_unknown() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .tokens(32000);

        assertEquals(Optional.empty(), file.read());
    }

    @Test
    void reads_on_after_the_tokens_when_the_head_count_comes_after_them() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .uint32("llama.embedding_length", 64)
                .tokens("<unk>", "<s>", "</s>")
                .uint32("llama.attention.head_count", 4)
                .end();

        assertEquals(Optional.of(new GgufMetadata("llama", 4096, 2 * 4 * (16 + 16), 3)), file.read());
    }

    @Test
    void reads_the_metadata_of_the_architecture_after_the_tokens() throws IOException {
        var file = new GgufWriter()
                .tokens("<unk>", "<s>", "</s>")
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .uint32("llama.embedding_length", 64)
                .uint32("llama.attention.head_count", 4)
                .end();

        assertEquals(Optional.of(new GgufMetadata("llama", 4096, 2 * 4 * (16 + 16), 3)), file.read());
    }

    @Test
    void metadata_with_more_layers_than_llama_cpp_accepts_is_unknown() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 513)
                .uint32("llama.context_length", 4096)
                .tokens(32000);

        assertEquals(Optional.empty(), file.read());
    }

    @Test
    void metadata_with_a_number_outside_the_range_of_a_32_bit_unsigned_integer_is_unknown() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint64("llama.context_length", 1L << 32)
                .tokens(32000);

        assertEquals(Optional.empty(), file.read());
    }

    @Test
    void metadata_with_a_length_of_2_to_the_63_or_more_is_unknown() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .arrayHeader("llama.attention.head_count_kv", -1)
                .tokens(32000);

        assertEquals(Optional.empty(), file.read());
    }

    @Test
    void a_skipped_string_longer_than_the_metadata_limit_is_unknown_without_reading_it() {
        var header = new GgufWriter()
                .string("general.architecture", "llama")
                .stringArrayHeader("general.tags", Long.MAX_VALUE)
                .bytes();
        var zeros = new InputStream() {
            @Override
            public int read() { return 0; }
        };
        // The stream never ends, so a reader which skips the string never returns.
        var in = new SequenceInputStream(new ByteArrayInputStream(header), zeros);

        var metadata = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> GgufMetadata.read(in));

        assertEquals(Optional.empty(), metadata);
    }

    @Test
    void an_empty_array_of_head_counts_counts_as_left_out() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .uint32("llama.embedding_length", 64)
                .int32Array("llama.attention.head_count")
                .tokens(32000);

        assertEquals(Optional.of(new GgufMetadata("llama", 4096, 0, 32000)), file.read());
    }

    @Test
    void a_stream_which_ends_before_the_tokens_is_unknown() throws IOException {
        var bytes = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .tokens(32000)
                .bytes();

        assertEquals(Optional.empty(), GgufMetadata.read(new ByteArrayInputStream(Arrays.copyOf(bytes, bytes.length - 20))));
    }

    @Test
    void a_file_which_is_not_gguf_is_unknown() throws IOException {
        assertEquals(Optional.empty(), GgufMetadata.read(new ByteArrayInputStream("not a GGUF file at all".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void a_gguf_file_of_version_1_is_unknown() throws IOException {
        var file = new GgufWriter(1)
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .tokens(32000);

        assertEquals(Optional.empty(), file.read());
    }

    @Test
    void a_value_of_an_unknown_type_ends_the_metadata_which_can_be_read() throws IOException {
        var file = new GgufWriter()
                .string("general.architecture", "llama")
                .uint32("llama.block_count", 2)
                .uint32("llama.context_length", 4096)
                .unknownType("llama.future_value")
                .tokens(32000);

        assertEquals(Optional.empty(), file.read());
    }

}
