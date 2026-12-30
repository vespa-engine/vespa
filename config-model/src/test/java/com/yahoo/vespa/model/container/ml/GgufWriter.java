// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Writes the start of a GGUF file: the header and the key-value pairs of its metadata, but no tensors.
 * The header announces 1000 key-value pairs, more than a test writes.
 * So a test fails for a reader which does not stop at the tokens.
 *
 * @author glebashnik
 */
public class GgufWriter {

    private static final int UINT32 = 4, INT32 = 5, FLOAT32 = 6, BOOL = 7, STRING = 8, ARRAY = 9, UINT64 = 10;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private int keys = 0;

    public GgufWriter() {
        this(3);
    }

    public GgufWriter(int version) {
        out.writeBytes("GGUF".getBytes(StandardCharsets.US_ASCII));
        int32(version);
        int64(0);
        int64(1000);
    }

    /**
     * Returns the start of a GGUF file with the given metadata, from one layer with one KV head.
     * The key and value lengths split the given number of key and value elements per token.
     */
    public static byte[] bytesOf(GgufMetadata metadata) {
        long keyLength = metadata.keyValueElementsPerToken() / 2;
        var architecture = metadata.architecture();
        return new GgufWriter()
                .string("general.architecture", architecture)
                .uint32(architecture + ".context_length", metadata.contextLength())
                .uint32(architecture + ".block_count", 1)
                .uint32(architecture + ".attention.head_count", metadata.keyValueElementsPerToken() > 0 ? 1 : 0)
                .uint32(architecture + ".attention.key_length", keyLength)
                .uint32(architecture + ".attention.value_length", metadata.keyValueElementsPerToken() - keyLength)
                .tokens(metadata.vocabularySize())
                .end()
                .bytes();
    }

    public GgufWriter string(String key, String value) {
        key(key, STRING);
        string(value);
        return this;
    }

    public GgufWriter uint32(String key, long value) {
        key(key, UINT32);
        int32((int) value);
        return this;
    }

    public GgufWriter uint64(String key, long value) {
        key(key, UINT64);
        int64(value);
        return this;
    }

    public GgufWriter float32(String key, float value) {
        key(key, FLOAT32);
        int32(Float.floatToIntBits(value));
        return this;
    }

    public GgufWriter bool(String key, boolean value) {
        key(key, BOOL);
        out.write(value ? 1 : 0);
        return this;
    }

    public GgufWriter int32Array(String key, int... values) {
        key(key, ARRAY);
        int32(INT32);
        int64(values.length);
        for (int value : values) int32(value);
        return this;
    }

    /** Writes an array of one string with the given length, but not the string. */
    public GgufWriter stringArrayHeader(String key, long stringLength) {
        key(key, ARRAY);
        int32(STRING);
        int64(1);
        int64(stringLength);
        return this;
    }

    /**
     * Writes the key and the header of an array of 32-bit integers, but no elements.
     * Takes a negative length for a length of 2^63 or more, since a reader reads the length as unsigned.
     */
    public GgufWriter arrayHeader(String key, long length) {
        key(key, ARRAY);
        int32(INT32);
        int64(length);
        return this;
    }

    public GgufWriter float32Array(String key, int length) {
        key(key, ARRAY);
        int32(FLOAT32);
        int64(length);
        for (int i = 0; i < length; i++) int32(Float.floatToIntBits(i));
        return this;
    }

    public GgufWriter stringArray(String key, String... values) {
        key(key, ARRAY);
        int32(STRING);
        int64(values.length);
        for (var value : values) string(value);
        return this;
    }

    public GgufWriter unknownType(String key) {
        key(key, 99);
        int32(0);
        return this;
    }

    public GgufWriter tokens(String... tokens) {
        return stringArray("tokenizer.ggml.tokens", tokens);
    }

    /** Writes the key and the array header of the tokens of the tokenizer, without the tokens. */
    public GgufWriter tokens(long count) {
        key("tokenizer.ggml.tokens", ARRAY);
        int32(STRING);
        int64(count);
        return this;
    }

    /** Sets the key-value count of the header to the number of pairs written so far. */
    public GgufWriter end() {
        var bytes = out.toByteArray();
        ByteBuffer.wrap(bytes, 16, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(keys);
        out.reset();
        out.writeBytes(bytes);
        return this;
    }

    public byte[] bytes() {
        return out.toByteArray();
    }

    public Optional<GgufMetadata> read() throws IOException {
        return GgufMetadata.read(new ByteArrayInputStream(bytes()));
    }

    private void key(String key, int type) {
        string(key);
        int32(type);
        keys++;
    }

    private void string(String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        int64(bytes.length);
        out.writeBytes(bytes);
    }

    private void int32(int value) {
        out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array());
    }

    private void int64(long value) {
        out.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array());
    }

}
