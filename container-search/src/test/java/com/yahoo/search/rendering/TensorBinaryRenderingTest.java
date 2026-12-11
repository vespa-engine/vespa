// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.rendering;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.yahoo.data.disclosure.DataSource;
import com.yahoo.io.GrowableByteBuffer;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorDataSource;
import com.yahoo.tensor.TensorType;
import com.yahoo.tensor.serialization.JsonFormat;
import com.yahoo.tensor.serialization.TypedBinaryFormat;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import static com.yahoo.tensor.TensorType.Value.BFLOAT16;
import static com.yahoo.tensor.TensorType.Value.DOUBLE;
import static com.yahoo.tensor.TensorType.Value.FLOAT;
import static com.yahoo.tensor.TensorType.Value.INT8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that a mapped tensor written straight from its binary form (TensorDataSource.fromSparseBinary)
 * gives exactly the same JSON bytes as the tensor decoded first and written by TensorDataSource,
 * which is what the JSON renderer did before. Tensors that the direct path does not accept must be
 * left to the decoder, which then gives its normal output or error.
 *
 * @author odosk
 */
public class TensorBinaryRenderingTest {

    private static final JsonFormat.EncodeOptions DEFAULT_OPTIONS = new JsonFormat.EncodeOptions(true, false, false);
    private static final JsonFactory FACTORY = new JsonFactory();

    private static final String ARABIC_INDIC_THREE = String.valueOf((char) 0x0663);
    private static final String FULLWIDTH_THREE = String.valueOf((char) 0xFF13);
    private static final String GRINNING_FACE = new String(Character.toChars(0x1F600)); // outside the 16-bit range

    @Test
    void numberLikeLabelsAreWrittenAsStored() {
        assertWrittenDirectly(new SparseWriter(FLOAT, "unit", "zone")
                                      .cell(1.5, "007", "0")
                                      .cell(2, "1999", "2000")
                                      .cell(3, "2001", "99999999999999999999")
                                      .cell(4, "-1", "+2"));
    }

    @Test
    void unitByZoneTensorIsWrittenDirectly() {
        String json = assertWrittenDirectly(new SparseWriter(FLOAT, "unit", "zone")
                                                    .cell(0.25, "u1", "z1")
                                                    .cell(0.5, "u2", "z1"));
        assertEquals("{\"type\":\"tensor<float>(unit{},zone{})\",\"cells\":[" +
                     "{\"address\":{\"unit\":\"u1\",\"zone\":\"z1\"},\"value\":0.25}," +
                     "{\"address\":{\"unit\":\"u2\",\"zone\":\"z1\"},\"value\":0.5}]}",
                     json);
    }

    @Test
    void unicodeDigitLabelsAreLeftToTheDecoder() {
        // The decoder turns a label of Unicode digits into a number label, so it is written as "3"
        String decoded = assertLeftToDecoder(new SparseWriter(FLOAT, "x", "y").cell(1, ARABIC_INDIC_THREE, "a"));
        assertTrue(decoded.contains("\"x\":\"3\""), decoded);
        assertLeftToDecoder(new SparseWriter(FLOAT, "x", "y").cell(1, FULLWIDTH_THREE, "a"));
    }

    @Test
    void nonAsciiLabelsAreLeftToTheDecoder() {
        assertLeftToDecoder(new SparseWriter(FLOAT, "x", "y").cell(1, "blåbær", "a"));
        assertLeftToDecoder(new SparseWriter(FLOAT, "x", "y").cell(1, GRINNING_FACE, "a"));
        assertLeftToDecoder(new SparseWriter(FLOAT, "x", "y").cell(1, new byte[] { (byte) 0xC3, 0x28 }, "a".getBytes()));
    }

    @Test
    void everyAsciiCharacterIsEscapedTheSame() {
        var writer = new SparseWriter(DOUBLE, "x", "y");
        for (char c = 1; c < 0x80; c++)
            writer.cell(c, "label " + c, "\"\\" + c);
        assertWrittenDirectly(writer);

        var oneDimension = new SparseWriter(DOUBLE, "x"); // labels are written as JSON field names
        for (char c = 1; c < 0x80; c++)
            oneDimension.cell(c, "\"\\" + c);
        assertWrittenDirectly(oneDimension);
    }

    @Test
    void everyCellTypeWritesSpecialValuesTheSame() {
        double[] values = { Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.0, 0.0, 1.0 / 3, 1e-40,
                            Float.MIN_VALUE, Float.MAX_VALUE, 1e300, 127, -128, 300, -1.5 };
        for (TensorType.Value cellType : TensorType.Value.values()) {
            var writer = new SparseWriter(cellType, "x", "y");
            for (int i = 0; i < values.length; i++)
                writer.cell(values[i], "a" + i, "b");
            assertWrittenDirectly(writer);
        }
    }

    @Test
    void tensorsWithThreeDimensionsAreWrittenDirectly() {
        assertWrittenDirectly(new SparseWriter(INT8, "a", "b", "c").cell(1, "1", "2", "3").cell(2, "1", "2", "4"));
    }

    @Test
    void emptyTensorIsWrittenDirectly() {
        assertWrittenDirectly(new SparseWriter(FLOAT, "x", "y"));
    }

    @Test
    void tensorsWithOneDimensionAreWrittenDirectly() {
        // Written as an object from label to value, not as a list of cells
        String json = assertWrittenDirectly(new SparseWriter(FLOAT, "x").cell(1, "a").cell(2, "7").cell(3, "\"q\""));
        assertEquals("{\"type\":\"tensor<float>(x{})\",\"cells\":{\"a\":1.0,\"7\":2.0,\"\\\"q\\\"\":3.0}}", json);
        assertWrittenDirectly(new SparseWriter(DOUBLE, "x"));
        assertDecoderFails(new SparseWriter(FLOAT, "x").cell(1, "a").cell(2, "a"));
    }

    @Test
    void tensorsWithNoDimensionsAreLeftToTheDecoder() {
        assertLeftToDecoder(new SparseWriter(DOUBLE));
    }

    @Test
    void duplicateAddressIsLeftToTheDecoderWhichFails() {
        assertDecoderFails(new SparseWriter(FLOAT, "x", "y").cell(1, "a", "b").cell(2, "a", "b"));
    }

    @Test
    void emptyLabelIsLeftToTheDecoderWhichFails() {
        assertDecoderFails(new SparseWriter(FLOAT, "x", "y").cell(1, "", "b"));
    }

    @Test
    void repeatedDimensionIsLeftToTheDecoderWhichFails() {
        assertDecoderFails(new SparseWriter(FLOAT, "x", "x").cell(1, "a", "b"));
    }

    @Test
    void unsortedDimensionsAreLeftToTheDecoder() {
        // The decoder sorts the dimensions but reads the labels in stored order, so they swap dimensions
        assertLeftToDecoder(new SparseWriter(FLOAT, "y", "x").cell(1, "a", "b"));
    }

    @Test
    void truncatedDataIsLeftToTheDecoder() {
        byte[] whole = new SparseWriter(FLOAT, "x", "y").cell(1, "a", "b").cell(2, "c", "d").bytes();
        for (int length = 0; length < whole.length; length++) {
            byte[] start = Arrays.copyOf(whole, length);
            assertTrue(TensorDataSource.fromSparseBinary(start, DEFAULT_OPTIONS).isEmpty(), "length " + length);
        }
    }

    @Test
    void wrongCellCountIsLeftToTheDecoderWhichFails() {
        var tooManyCells = new SparseWriter(FLOAT, "x", "y").cell(1, "a", "b").declareCellCount(1_000_000);
        assertFalse(renderBothWays(tooManyCells.bytes()));
        assertThrows(RuntimeException.class, () -> decode(tooManyCells.bytes()));
    }

    @Test
    void denseAndMixedTensorsAreLeftToTheDecoder() {
        assertLeftToDecoder(TypedBinaryFormat.encode(Tensor.from("tensor<float>(x[2]):[1, 2]")));
        assertLeftToDecoder(TypedBinaryFormat.encode(Tensor.from("tensor<float>(m{},x[2]):{a:[1, 2]}")));
    }

    @Test
    void otherRenderOptionsAreLeftToTheDecoder() {
        byte[] data = new SparseWriter(FLOAT, "x", "y").cell(1, "a", "b").bytes();
        assertTrue(TensorDataSource.fromSparseBinary(data, DEFAULT_OPTIONS).isPresent());
        assertTrue(TensorDataSource.fromSparseBinary(data, new JsonFormat.EncodeOptions(false, false, false)).isEmpty());
        assertTrue(TensorDataSource.fromSparseBinary(data, new JsonFormat.EncodeOptions(true, true, false)).isEmpty());
        assertTrue(TensorDataSource.fromSparseBinary(data, new JsonFormat.EncodeOptions(true, false, true)).isEmpty());
    }

    @Test
    void onlyFieldConsumerItselfTakesBinaryTensors() throws IOException {
        byte[] data = new SparseWriter(FLOAT, "x", "y").cell(1, "a", "b").bytes();
        var settings = new JsonRenderer.FieldConsumerSettings();
        settings.init(); // JSON output with the default tensor options
        JsonGenerator generator = FACTORY.createGenerator(new ByteArrayOutputStream());
        assertTrue(new JsonRenderer.FieldConsumer(generator, settings).acceptTensorBinary("$hidden", data));

        var subclassForJson = new JsonRenderer.FieldConsumer(generator, settings) { };
        assertFalse(subclassForJson.acceptTensorBinary("field", data));
        var subclassWithoutGenerator = new JsonRenderer.FieldConsumer(false, true, true) { };
        assertFalse(subclassWithoutGenerator.acceptTensorBinary("field", data));
    }

    /**
     * Renders thousands of random tensors both ways. A failure names the seed, so it can be reproduced
     * by running randomTensor with that seed.
     */
    @Test
    void randomTensorsGiveTheSameBytes() {
        long firstSeed = 20261211;
        int writtenDirectly = 0;
        int count = 4000;
        for (long seed = firstSeed; seed < firstSeed + count; seed++) {
            byte[] data = randomTensor(new Random(seed));
            try {
                if (renderBothWays(data)) writtenDirectly++;
            }
            catch (AssertionError e) {
                throw new AssertionError("Seed " + seed + ", tensor " + describe(data) + ": " + e.getMessage(), e);
            }
        }
        assertTrue(writtenDirectly > count / 5, "Only " + writtenDirectly + " of " + count + " written directly");
    }

    private static String assertWrittenDirectly(SparseWriter writer) {
        byte[] data = writer.bytes();
        assertTrue(renderBothWays(data), "Expected to be written directly: " + describe(data));
        return renderDecoded(data);
    }

    private static String assertLeftToDecoder(SparseWriter writer) {
        return assertLeftToDecoder(writer.bytes());
    }

    private static String assertLeftToDecoder(byte[] data) {
        assertFalse(renderBothWays(data), "Expected to be left to the decoder: " + describe(data));
        return renderDecoded(data);
    }

    private static void assertDecoderFails(SparseWriter writer) {
        byte[] data = writer.bytes();
        assertFalse(renderBothWays(data));
        assertThrows(IllegalArgumentException.class, () -> decode(data));
    }

    /**
     * Renders the data the old way (decode, then TensorDataSource), and also directly when the direct path
     * accepts it, and checks that the bytes are equal. Data the decoder rejects must not be accepted directly.
     *
     * @return whether the data was written directly
     */
    private static boolean renderBothWays(byte[] data) {
        Optional<DataSource> direct = TensorDataSource.fromSparseBinary(data, DEFAULT_OPTIONS);
        String decoded;
        try {
            decoded = renderDecoded(data);
        }
        catch (RuntimeException e) {
            assertTrue(direct.isEmpty(), "Accepted directly, but the decoder fails with " + e);
            return false;
        }
        direct.ifPresent(source -> assertEquals(decoded, render(source)));
        return direct.isPresent();
    }

    private static Tensor decode(byte[] data) {
        return TypedBinaryFormat.decode(Optional.empty(), GrowableByteBuffer.wrap(data));
    }

    private static String renderDecoded(byte[] data) {
        return render(new TensorDataSource(decode(data), DEFAULT_OPTIONS));
    }

    /** Renders with the same data sinks as JsonRenderer uses for tensors. Returns each byte as one character. */
    private static String render(DataSource source) {
        try {
            var out = new ByteArrayOutputStream();
            JsonGenerator generator = FACTORY.createGenerator(out);
            source.emit(new NonFiniteToNullDataSink(JsonGeneratorDataSink.withFieldNameCache(generator, false)));
            generator.close();
            return out.toString(StandardCharsets.ISO_8859_1);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String describe(byte[] data) {
        String text;
        try {
            text = decode(data).toString();
        }
        catch (RuntimeException e) {
            text = "not decodable: " + e.getMessage();
        }
        return HexFormat.of().formatHex(data) + " (" + text + ")";
    }

    private static final String[] dimensionNames = { "a", "b", "unit", "x", "x_1", "zone" };
    private static final String[] labels = { "", "0", "7", "007", "1999", "2000", "2001", "99999999999999999999",
                                             "-1", "a", "zone-1", "\"", "\\", "\n", String.valueOf((char) 1),
                                             "ab\"c\\d", ARABIC_INDIC_THREE, ARABIC_INDIC_THREE + ARABIC_INDIC_THREE,
                                             FULLWIDTH_THREE, "blåbær", GRINNING_FACE, "x y" };
    private static final double[] values = { Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.0, 0.0,
                                             1, -1, 0.1, 1.0 / 3, 1e-40, Float.MIN_VALUE, Float.MAX_VALUE, 1e300,
                                             127, -128, 300 };

    /**
     * Returns a random tensor in binary form: mostly mapped tensors with one to three dimensions, random
     * cell types, labels and values, sometimes with repeated cells or unsorted dimensions, and some
     * dense and mixed tensors.
     */
    private static byte[] randomTensor(Random random) {
        int kind = random.nextInt(20);
        if (kind == 0) return TypedBinaryFormat.encode(Tensor.from("tensor<float>(x[2]):[" + randomValue(random) + ", 1]"));
        if (kind == 1) return TypedBinaryFormat.encode(Tensor.from("tensor(m{},x[1]):{a:[" + randomValue(random) + "]}"));

        TensorType.Value cellType = TensorType.Value.values()[random.nextInt(TensorType.Value.values().length)];
        List<String> dimensions = new ArrayList<>();
        int rank = 1 + random.nextInt(3);
        for (int i = 0; i < rank; i++)
            dimensions.add(dimensionNames[random.nextInt(dimensionNames.length)]);
        if (random.nextInt(10) != 0) // Usually as the encoder stores them: sorted and unique
            dimensions = dimensions.stream().distinct().sorted().toList();

        var writer = new SparseWriter(cellType, dimensions.toArray(new String[0]));
        int cellCount = random.nextInt(8);
        String[] previous = null;
        for (int cell = 0; cell < cellCount; cell++) {
            String[] address = new String[dimensions.size()];
            for (int i = 0; i < address.length; i++)
                address[i] = randomLabel(random);
            if (previous != null && random.nextInt(15) == 0)
                address = previous; // the same address twice
            writer.cell(randomValue(random), address);
            previous = address;
        }
        return writer.bytes();
    }

    /** Returns mostly plain ASCII labels, which can be written directly, and sometimes one that cannot. */
    private static String randomLabel(Random random) {
        int kind = random.nextInt(20);
        if (kind == 0) return labels[random.nextInt(labels.length)];
        if (kind < 5) return String.valueOf(random.nextInt(4000)); // around the cache of small number labels
        var label = new StringBuilder();
        int length = 1 + random.nextInt(5);
        for (int i = 0; i < length; i++) {
            if (kind < 19)
                label.append((char) (' ' + random.nextInt(0x60))); // printable ASCII
            else
                label.appendCodePoint(random.nextInt(8) == 0 ? 0x10000 + random.nextInt(0x1000) : 1 + random.nextInt(0x800));
        }
        return label.toString();
    }

    private static double randomValue(Random random) {
        return random.nextBoolean() ? values[random.nextInt(values.length)] : random.nextGaussian() * 1000;
    }

    /** Writes the sparse binary format by hand, so tests can also store data the encoder never produces. */
    private static class SparseWriter {

        private final TensorType.Value cellType;
        private final String[] dimensions;
        private final List<byte[][]> addresses = new ArrayList<>();
        private final List<Double> cellValues = new ArrayList<>();
        private Integer declaredCellCount = null; // the number of cells written, unless set

        SparseWriter(TensorType.Value cellType, String... dimensions) {
            this.cellType = cellType;
            this.dimensions = dimensions;
        }

        SparseWriter cell(double value, String... labels) {
            byte[][] address = new byte[labels.length][];
            for (int i = 0; i < labels.length; i++)
                address[i] = labels[i].getBytes(StandardCharsets.UTF_8);
            return cell(value, address);
        }

        /** Stores this number of cells in the data instead of the number of cells added. */
        SparseWriter declareCellCount(int count) {
            declaredCellCount = count;
            return this;
        }

        SparseWriter cell(double value, byte[]... labels) {
            addresses.add(labels);
            cellValues.add(value);
            return this;
        }

        byte[] bytes() {
            var buffer = new GrowableByteBuffer();
            if (cellType == DOUBLE) {
                buffer.putInt1_4Bytes(1); // sparse
            } else {
                buffer.putInt1_4Bytes(5); // sparse with a cell type
                buffer.putInt1_4Bytes(cellTypeCode());
            }
            buffer.putInt1_4Bytes(dimensions.length);
            for (String dimension : dimensions)
                buffer.putUtf8String(dimension);
            buffer.putInt1_4Bytes(declaredCellCount != null ? declaredCellCount : addresses.size());
            for (int cell = 0; cell < addresses.size(); cell++) {
                for (byte[] label : addresses.get(cell)) {
                    buffer.putInt1_4Bytes(label.length);
                    buffer.put(label);
                }
                putValue(buffer, cellValues.get(cell));
            }
            buffer.flip();
            byte[] result = new byte[buffer.remaining()];
            buffer.get(result);
            return result;
        }

        private int cellTypeCode() {
            return switch (cellType) {
                case DOUBLE -> 0;
                case FLOAT -> 1;
                case BFLOAT16 -> 2;
                case INT8 -> 3;
            };
        }

        private void putValue(GrowableByteBuffer buffer, double value) {
            switch (cellType) {
                case DOUBLE -> buffer.putDouble(value);
                case FLOAT -> buffer.putFloat((float) value);
                case BFLOAT16 -> buffer.putShort((short) (Float.floatToRawIntBits((float) value) >>> 16));
                case INT8 -> buffer.put((byte) value);
            }
        }

    }

}
