// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.tensor.serialization;

import com.yahoo.io.GrowableByteBuffer;
import com.yahoo.tensor.TensorType;

import java.util.Arrays;
import java.util.Optional;

/**
 * The cells of a mapped tensor, read straight from the sparse binary format
 * without creating a Tensor. Cells are kept in the order they are stored, which is also the order
 * of the cells in the MappedTensor that TypedBinaryFormat.decode builds from the same data.
 *
 * @author odosk
 */
public class SparseBinaryCells {

    private final TensorType type;
    private final String[] labels; // the labels of each cell, in dimension order, one cell after another
    private final double[] values;

    private SparseBinaryCells(TensorType type, String[] labels, double[] values) {
        this.type = type;
        this.labels = labels;
        this.values = values;
    }

    public TensorType type() { return type; }
    public int size() { return values.length; }
    public double value(int cell) { return values[cell]; }
    public String label(int cell, int dimension) { return labels[cell * type.rank() + dimension]; }

    /**
     * Reads the cells, if the data can be written straight from its stored form with the same result
     * as decoding it to a Tensor first. That holds when the data is in the sparse format, has one or
     * more dimensions stored in sorted order, every label is plain ASCII and not empty, so the tensor
     * code keeps each label exactly as stored, and no two cells have the same address.
     * Returns empty otherwise, also for malformed data: TypedBinaryFormat.decode then gives the normal
     * result or error.
     */
    public static Optional<SparseBinaryCells> read(byte[] data) {
        try {
            return Optional.ofNullable(readOrNull(GrowableByteBuffer.wrap(data)));
        } catch (RuntimeException e) { // Malformed data: decode reports it
            return Optional.empty();
        }
    }

    private static SparseBinaryCells readOrNull(GrowableByteBuffer buffer) {
        SparseBinaryFormat format = TypedBinaryFormat.sparseFormatOrNull(buffer);
        if (format == null) return null;
        TensorType type = readType(buffer, format.valueType());
        if (type == null) return null;

        int rank = type.rank();
        int cellCount = buffer.getInt1_4Bytes();
        // Each cell needs at least two bytes per label (length and one character) and one for the value.
        // Checking this first means a wrong cell count cannot make us allocate much more than the data size.
        if ((long) cellCount * (2L * rank + 1) > buffer.remaining()) return null;
        String[] labels = new String[cellCount * rank];
        double[] values = new double[cellCount];
        long[] addressHashes = new long[cellCount];
        for (int cell = 0; cell < cellCount; cell++) {
            long addressHash = 0;
            for (int dimension = 0; dimension < rank; dimension++) {
                String label = buffer.getUtf8String();
                if ( ! isPlainAsciiLabel(label)) return null;
                labels[cell * rank + dimension] = label;
                addressHash = addressHash * 1_000_003 + label.hashCode();
            }
            values[cell] = format.decodeValue(buffer);
            addressHashes[cell] = addressHash;
        }
        if (hasRepeatedAddressHash(addressHashes)) return null;
        return new SparseBinaryCells(type, labels, values);
    }

    /**
     * Reads the dimensions with the same type builder calls as decode. Returns null for no dimensions
     * (decode makes an indexed tensor of those), and when the stored dimensions are not in the sorted
     * order the type uses, since decode then pairs the labels with other dimensions than they were stored for.
     */
    private static TensorType readType(GrowableByteBuffer buffer, TensorType.Value valueType) {
        int dimensionCount = buffer.getInt1_4Bytes();
        if (dimensionCount < 1 || dimensionCount > buffer.remaining()) return null;
        String[] storedNames = new String[dimensionCount];
        TensorType.Builder builder = new TensorType.Builder(valueType);
        for (int i = 0; i < dimensionCount; i++) {
            storedNames[i] = buffer.getUtf8String();
            builder.mapped(storedNames[i]);
        }
        TensorType type = builder.build();
        for (int i = 0; i < dimensionCount; i++) {
            if ( ! type.dimensions().get(i).name().equals(storedNames[i])) return null;
        }
        return type;
    }

    /**
     * Returns whether the label is not empty and has only ASCII characters.
     * Decode rejects an empty label, and it can turn other labels into a different one:
     * a label of Unicode digits, such as the Arabic-Indic digit three, becomes the number label "3".
     * Plain ASCII labels are kept exactly, and two of them name the same label only when they are equal.
     */
    private static boolean isPlainAsciiLabel(String label) {
        if (label.isEmpty()) return false;
        for (int i = 0; i < label.length(); i++) {
            if (label.charAt(i) >= 0x80) return false; // also catches bytes that are not valid UTF-8
        }
        return true;
    }

    /**
     * Returns whether two cells have the same address hash, and sorts the hashes.
     * Two cells with the same address make decode fail. Two different addresses with the same hash are rare,
     * and only mean those cells are decoded instead, which is always safe.
     */
    private static boolean hasRepeatedAddressHash(long[] addressHashes) {
        Arrays.sort(addressHashes);
        for (int i = 1; i < addressHashes.length; i++) {
            if (addressHashes[i] == addressHashes[i - 1]) return true;
        }
        return false;
    }

}
