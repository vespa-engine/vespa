// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Values from the metadata of a GGUF model file.
 * These values decide the memory which llama.cpp uses for the model besides its weights.
 *
 * @param architecture the architecture of the model, such as qwen3 or bert, from general.architecture
 * @param contextLength the context length which the model was trained with, from {architecture}.context_length
 * @param keyValueElementsPerToken the number of key and value elements which a KV cache holds for one token, in all layers.
 *                                 It is 0 for a model without attention heads in its first layer.
 *                                 It is an upper bound for models with sliding-window or recurrent layers.
 *                                 llama.cpp keeps fewer tokens for a sliding-window layer, and no KV cache for a recurrent layer.
 * @param vocabularySize the number of tokens of the tokenizer, or 0 if the metadata has no tokens
 * @author glebashnik
 */
public record GgufMetadata(String architecture, long contextLength, long keyValueElementsPerToken, long vocabularySize) {

    private static final int MAGIC = 0x46554747; // "GGUF" in little-endian order
    private static final String TOKENS_KEY = "tokenizer.ggml.tokens";
    // A corrupt length in the metadata must not make the reader skip through a whole model file.
    private static final long MAX_METADATA_BYTES = 64L * 1024 * 1024;
    // llama.cpp's LLAMA_MAX_LAYERS. Per-layer arrays, such as the head counts, are not longer than this.
    private static final int MAX_LAYERS = 512;
    private static final long MAX_UINT32 = 0xffffffffL;
    private static final List<String> ARCHITECTURE_KEY_SUFFIXES = List.of(
            ".block_count", ".context_length", ".embedding_length", ".attention.head_count", ".attention.head_count_kv",
            ".attention.key_length", ".attention.value_length");

    private static final int UINT8 = 0, INT8 = 1, UINT16 = 2, INT16 = 3, UINT32 = 4, INT32 = 5, FLOAT32 = 6,
                             BOOL = 7, STRING = 8, ARRAY = 9, UINT64 = 10, INT64 = 11, FLOAT64 = 12;

    public GgufMetadata {
        Objects.requireNonNull(architecture);
    }

    /**
     * Reads the metadata from the start of a GGUF file of version 2 or 3.
     * Returns empty if the stream is not such a file.
     * Also returns empty if the stream ends before the metadata which this method needs.
     * Also returns empty if the metadata lacks the architecture, its block count or its context length.
     * This method stops at the tokens of the tokenizer, which take megabytes, so that it reads only the first kilobytes.
     * llama.cpp's converters write the architecture, its block count, context length and head count before the tokens.
     * If a file has the tokens first, this method reads on after them.
     */
    static Optional<GgufMetadata> read(InputStream in) throws IOException {
        try {
            return read(new LittleEndianReader(new BufferedInputStream(in)));
        }
        catch (EOFException | UnreadableMetadataException e) {
            return Optional.empty();
        }
    }

    private static Optional<GgufMetadata> read(LittleEndianReader reader) throws IOException {
        if (reader.int32() != MAGIC) return Optional.empty();

        int version = reader.int32();
        if (version != 2 && version != 3) return Optional.empty();

        reader.int64(); // The number of tensors
        long metadataKvCount = reader.int64();
        var strings = new HashMap<String, String>();
        var numbers = new HashMap<String, long[]>();
        var keys = new HashSet<String>();
        long vocabularySize = 0;
        for (long i = 0; i < metadataKvCount; i++) {
            var key = reader.string();
            keys.add(key);
            int type = reader.int32();
            if (key.equals(TOKENS_KEY) && type == ARRAY) {
                int elementType = reader.int32();
                vocabularySize = reader.length();
                if (canStopAtTokens(strings, numbers, keys)) break;

                for (long token = 0; token < vocabularySize; token++)
                    skipValue(reader, elementType);
            }
            else {
                readValue(reader, key, type, strings, numbers);
            }
        }
        return metadata(strings, numbers, vocabularySize);
    }

    // A missing head count stands for a model without attention heads, which has no KV cache.
    // So the reader needs the key of the head count before it stops at the tokens.
    private static boolean canStopAtTokens(Map<String, String> strings, Map<String, long[]> numbers, Set<String> keys) {
        var architecture = strings.get("general.architecture");
        return architecture != null
               && numbers.containsKey(architecture + ".block_count")
               && numbers.containsKey(architecture + ".context_length")
               && keys.contains(architecture + ".attention.head_count");
    }

    private static void readValue(LittleEndianReader reader, String key, int type,
                                  Map<String, String> strings, Map<String, long[]> numbers) throws IOException {
        if (type == STRING) {
            strings.put(key, reader.string());
        }
        else if (type == ARRAY) {
            int elementType = reader.int32();
            long length = reader.length();
            if (isInteger(elementType) && length >= 1 && length <= MAX_LAYERS) {
                var values = new long[(int) length];
                for (int i = 0; i < length; i++)
                    values[i] = reader.integer(elementType);
                numbers.put(key, values);
            }
            else {
                for (long i = 0; i < length; i++)
                    skipValue(reader, elementType);
            }
        }
        else if (isInteger(type)) {
            numbers.put(key, new long[] { reader.integer(type) });
        }
        else {
            skipValue(reader, type);
        }
    }

    private static void skipValue(LittleEndianReader reader, int type) throws IOException {
        switch (type) {
            case UINT8, INT8, BOOL -> reader.skip(1);
            case UINT16, INT16 -> reader.skip(2);
            case UINT32, INT32, FLOAT32 -> reader.skip(4);
            case UINT64, INT64, FLOAT64 -> reader.skip(8);
            case STRING -> reader.skip(reader.length());
            case ARRAY -> {
                int elementType = reader.int32();
                long length = reader.length();
                for (long i = 0; i < length; i++)
                    skipValue(reader, elementType);
            }
            // The length of a value of an unknown type is unknown, so nothing after it can be read.
            default -> throw new UnreadableMetadataException("Unknown GGUF value type " + type);
        }
    }

    private static boolean isInteger(int type) {
        return switch (type) {
            case UINT8, INT8, UINT16, INT16, UINT32, INT32, UINT64, INT64 -> true;
            default -> false;
        };
    }

    /**
     * Returns the metadata from the given values.
     * A value which is left out gets the default of llama.cpp, see {@code llama_model::load_hparams}.
     * The number of KV heads defaults to the number of heads.
     * The key and value lengths default to the embedding length divided by the number of heads of the first layer.
     * A model without heads in its first layer has key and value lengths of 0 in llama.cpp.
     * A number of heads can be one value for all layers, or one value per layer.
     * Returns empty for values which llama.cpp rejects.
     * llama.cpp rejects more than {@link #MAX_LAYERS} layers.
     * llama.cpp stores these values as 32-bit unsigned integers, and rejects numbers outside that range.
     * Also returns empty if the number of key and value elements per token does not fit in a long.
     */
    private static Optional<GgufMetadata> metadata(Map<String, String> strings, Map<String, long[]> numbers, long vocabularySize) {
        var architecture = strings.get("general.architecture");
        if (architecture == null) return Optional.empty();

        for (var suffix : ARCHITECTURE_KEY_SUFFIXES) {
            var values = numbers.get(architecture + suffix);
            if (values != null && Arrays.stream(values).anyMatch(value -> value < 0 || value > MAX_UINT32)) return Optional.empty();
        }
        if (vocabularySize < 0 || vocabularySize > MAX_UINT32) return Optional.empty();

        var blockCount = numbers.get(architecture + ".block_count");
        var contextLength = numbers.get(architecture + ".context_length");
        if (blockCount == null || contextLength == null || blockCount[0] > MAX_LAYERS) return Optional.empty();

        int layers = (int) blockCount[0];
        var headCounts = numbers.getOrDefault(architecture + ".attention.head_count", new long[] { 0 });
        var keyValueHeadCounts = numbers.getOrDefault(architecture + ".attention.head_count_kv", headCounts);
        long keyValueElementsPerToken = 0;
        if (headCounts[0] > 0) {
            var embeddingLength = numbers.get(architecture + ".embedding_length");
            long defaultHeadLength = embeddingLength == null ? 0 : embeddingLength[0] / headCounts[0];
            long keyLength = numbers.getOrDefault(architecture + ".attention.key_length", new long[] { defaultHeadLength })[0];
            long valueLength = numbers.getOrDefault(architecture + ".attention.value_length", new long[] { defaultHeadLength })[0];
            try {
                for (int layer = 0; layer < layers; layer++)
                    keyValueElementsPerToken = Math.addExact(keyValueElementsPerToken,
                                                             Math.multiplyExact(valueOfLayer(keyValueHeadCounts, layer), keyLength + valueLength));
            }
            catch (ArithmeticException e) {
                return Optional.empty();
            }
        }
        return Optional.of(new GgufMetadata(architecture, contextLength[0], keyValueElementsPerToken, vocabularySize));
    }

    private static long valueOfLayer(long[] values, int layer) {
        if (values.length == 1) return values[0];
        return layer < values.length ? values[layer] : 0;
    }

    /** Reads the little-endian values of GGUF, and counts the bytes it reads to stop at {@link #MAX_METADATA_BYTES}. */
    private static class LittleEndianReader {

        private final InputStream in;
        private final ByteBuffer buffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        private long position = 0;

        LittleEndianReader(InputStream in) {
            this.in = in;
        }

        int int32() throws IOException {
            return buffer.clear().put(bytes(4)).flip().getInt();
        }

        long int64() throws IOException {
            return buffer.clear().put(bytes(8)).flip().getLong();
        }

        // A long holds every integer type of GGUF, except a UINT64 value of 2^63 or more, which becomes negative.
        // A value of 2^63 or more is larger than any valid count or length in the metadata.
        long integer(int type) throws IOException {
            return switch (type) {
                case UINT8 -> bytes(1)[0] & 0xff;
                case INT8 -> bytes(1)[0];
                case UINT16 -> buffer.clear().put(bytes(2)).flip().getShort() & 0xffff;
                case INT16 -> buffer.clear().put(bytes(2)).flip().getShort();
                case UINT32 -> int32() & 0xffffffffL;
                case INT32 -> int32();
                case UINT64, INT64 -> int64();
                default -> throw new IllegalArgumentException("Not an integer type: " + type);
            };
        }

        String string() throws IOException {
            long length = length();
            if (length > Integer.MAX_VALUE) throw new UnreadableMetadataException("Invalid GGUF string length " + length);
            return new String(bytes((int) length), StandardCharsets.UTF_8);
        }

        // GGUF stores the lengths of strings and arrays as 64-bit unsigned integers.
        // A length of 2^63 or more does not fit in a long, and is longer than any file.
        long length() throws IOException {
            long length = int64();
            if (length < 0) throw new UnreadableMetadataException("Invalid GGUF length " + Long.toUnsignedString(length));
            return length;
        }

        void skip(long count) throws IOException {
            advance(count);
            in.skipNBytes(count);
        }

        private byte[] bytes(int count) throws IOException {
            advance(count);
            var bytes = in.readNBytes(count);
            if (bytes.length < count) throw new EOFException();
            return bytes;
        }

        private void advance(long count) throws UnreadableMetadataException {
            if (count < 0 || count > MAX_METADATA_BYTES - position)
                throw new UnreadableMetadataException("The GGUF metadata is longer than " + MAX_METADATA_BYTES + " bytes");
            position += count;
        }

    }

    private static class UnreadableMetadataException extends IOException {

        UnreadableMetadataException(String message) {
            super(message);
        }

    }

}
