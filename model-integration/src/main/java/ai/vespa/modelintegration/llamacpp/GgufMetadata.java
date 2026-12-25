// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.modelintegration.llamacpp;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Reads the metadata of a GGUF file: the key-value pairs in its header, before the tensors.
 * See https://github.com/ggml-org/ggml/blob/master/docs/gguf.md
 *
 * @author ingridhabrekke
 */
public final class GgufMetadata {

    private static final int MAGIC = 0x46554747; // "GGUF", little-endian
    private static final int STRING_TYPE = 8;
    private static final int ARRAY_TYPE = 9;
    private static final long MAX_KEY_LENGTH = 65535; // The GGUF format limits keys to 65535 bytes

    private GgufMetadata() { }

    /**
     * Returns the string value of the key in the metadata of the GGUF file, or empty if the file has no such key.
     *
     * @throws IllegalArgumentException if the file is not a GGUF file of version 2 or 3, or the value is not a string
     * @throws IOException if the file cannot be read, or ends before its metadata does
     */
    public static Optional<String> stringValue(Path file, String key) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16))) {
            if (readInt(in) != MAGIC)
                throw new IllegalArgumentException(file + " is not a GGUF file");
            int version = readInt(in);
            if (version != 2 && version != 3)
                throw new IllegalArgumentException(file + " has GGUF version " + version + ", but only versions 2 and 3 are read");
            readLong(in); // The number of tensors
            long keyValueCount = readLong(in);
            for (long i = 0; i < keyValueCount; i++) {
                var currentKey = readString(in, MAX_KEY_LENGTH, file);
                int type = readInt(in);
                if ( ! currentKey.equals(key)) {
                    skipValue(in, type, file);
                    continue;
                }
                if (type != STRING_TYPE)
                    throw new IllegalArgumentException("The value of " + key + " in " + file + " has type " + type + ", not string");
                return Optional.of(readString(in, Long.MAX_VALUE, file));
            }
            return Optional.empty();
        }
    }

    private static void skipValue(DataInputStream in, int type, Path file) throws IOException {
        if (type == STRING_TYPE) {
            in.skipNBytes(stringLength(in, Long.MAX_VALUE, file));
        }
        else if (type == ARRAY_TYPE) {
            int elementType = readInt(in);
            long count = readLong(in);
            if (count < 0) throw new IllegalArgumentException(file + " has an array of negative length");
            if (elementType == STRING_TYPE || elementType == ARRAY_TYPE) {
                for (long i = 0; i < count; i++) skipValue(in, elementType, file);
            }
            else {
                in.skipNBytes(Math.multiplyExact(count, fixedSize(elementType, file)));
            }
        }
        else {
            in.skipNBytes(fixedSize(type, file));
        }
    }

    private static long fixedSize(int type, Path file) {
        return switch (type) {
            case 0, 1, 7 -> 1;    // uint8, int8, bool
            case 2, 3 -> 2;       // uint16, int16
            case 4, 5, 6 -> 4;    // uint32, int32, float32
            case 10, 11, 12 -> 8; // uint64, int64, float64
            default -> throw new IllegalArgumentException(file + " has a metadata value of unknown type " + type);
        };
    }

    private static String readString(DataInputStream in, long maxLength, Path file) throws IOException {
        long length = stringLength(in, Math.min(maxLength, Integer.MAX_VALUE - 8), file);
        var bytes = new byte[(int) length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static long stringLength(DataInputStream in, long maxLength, Path file) throws IOException {
        long length = readLong(in);
        if (length < 0 || length > maxLength)
            throw new IllegalArgumentException(file + " has a metadata string of length " + Long.toUnsignedString(length));
        return length;
    }

    private static int readInt(DataInputStream in) throws IOException {
        return Integer.reverseBytes(in.readInt());
    }

    private static long readLong(DataInputStream in) throws IOException {
        return Long.reverseBytes(in.readLong());
    }

}
