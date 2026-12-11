// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.tensor;

import com.yahoo.data.disclosure.DataSink;
import com.yahoo.data.disclosure.DataSource;
import com.yahoo.tensor.serialization.JsonFormat;
import com.yahoo.tensor.serialization.SparseBinaryCells;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * Emits tensor data to a DataSink, allowing format-agnostic tensor rendering.
 * This eliminates the need for intermediate JSON string creation.
 *
 * @author andreer
 * @author arnej
 */
public class TensorDataSource implements DataSource {

    private final Tensor tensor;
    private final JsonFormat.EncodeOptions options;
    private final boolean wrapAndType;

    public TensorDataSource(Tensor tensor, JsonFormat.EncodeOptions options) {
        this.tensor = tensor;
        this.options = options;
        this.wrapAndType = !options.directValues();
    }

    /** The default JSON options: an object with "type" and the tensor in short form. */
    private static final JsonFormat.EncodeOptions defaultOptions = new JsonFormat.EncodeOptions(true, false, false);

    /**
     * Returns a data source that writes a mapped tensor straight from its sparse binary form, without creating a Tensor. It makes the same sink calls as a TensorDataSource
     * for the decoded tensor, so the output is the same.
     * Returns empty when the tensor must be decoded and written by a TensorDataSource instead:
     * for other options than the defaults, and for data SparseBinaryCells.read does not accept.
     */
    public static Optional<DataSource> fromSparseBinary(byte[] data, JsonFormat.EncodeOptions options) {
        if ( ! options.equals(defaultOptions)) return Optional.empty();
        return SparseBinaryCells.read(data).map(cells -> sink -> emitSparseCells(cells, sink));
    }

    /** Writes the same as emit, with the default options, writes for the decoded tensor. */
    private static void emitSparseCells(SparseBinaryCells cells, DataSink sink) {
        sink.startObject();
        sink.fieldName("type");
        sink.stringValue(cells.type().toString());
        sink.fieldName("cells");
        if (cells.type().rank() == 1)
            emitSparseCellsByLabel(cells, sink);
        else
            emitSparseCellList(cells, sink);
        sink.endObject();
    }

    /** As emitSingleDimensionCells: an object from label to value. */
    private static void emitSparseCellsByLabel(SparseBinaryCells cells, DataSink sink) {
        sink.startObject();
        for (int cell = 0; cell < cells.size(); cell++) {
            sink.fieldName(cells.label(cell, 0));
            emitValue(cells.value(cell), cells.type().valueType(), sink);
        }
        sink.endObject();
    }

    /** As emitCells: a list of objects with an address and a value. */
    private static void emitSparseCellList(SparseBinaryCells cells, DataSink sink) {
        List<TensorType.Dimension> dimensions = cells.type().dimensions();
        sink.startArray();
        for (int cell = 0; cell < cells.size(); cell++) {
            sink.startObject();
            sink.fieldName("address");
            sink.startObject();
            for (int dimension = 0; dimension < dimensions.size(); dimension++) {
                sink.fieldName(dimensions.get(dimension).name());
                sink.stringValue(cells.label(cell, dimension));
            }
            sink.endObject();
            sink.fieldName("value");
            emitValue(cells.value(cell), cells.type().valueType(), sink);
            sink.endObject();
        }
        sink.endArray();
    }

    @Override
    public void emit(DataSink sink) {
        wrapStart(sink);
        if (wrapAndType) {
            sink.fieldName("type");
            sink.stringValue(tensor.type().toString());
        }
        if (options.shortForm()) {
            emitShortForm(sink);
        } else {
            emitLongForm(sink);
        }
        wrapEnd(sink);
    }

    private void emitShortForm(DataSink sink) {
        if (tensor instanceof IndexedTensor denseTensor) {
            startField("values", sink);
            if (options.hexForDensePart()) {
                sink.stringValue(asHexString(denseTensor));
            } else {
                emitDenseValues(denseTensor, sink);
            }
        } else if (tensor instanceof MappedTensor mapped && tensor.type().dimensions().size() == 1) {
            startField("cells", sink);
            emitSingleDimensionCells(mapped, sink);
        } else if (tensor instanceof MixedTensor mixed && tensor.type().hasMappedDimensions()) {
            boolean singleMapped = tensor.type().dimensions().stream()
                    .filter(TensorType.Dimension::isMapped).count() == 1;
            if (singleMapped) {
                startField("blocks", sink);
                emitLabeledBlocks(mixed, sink);
            } else {
                startField("blocks", sink);
                emitAddressedBlocks(mixed, sink);
            }
        } else {
            startField("cells", sink);
            emitCells(sink);
        }
    }

    private void emitLongForm(DataSink sink)  {
        startField("cells", sink);
        emitCells(sink);
    }

    private void emitCells(DataSink sink)  {
        List<TensorType.Dimension> dimensions = tensor.type().dimensions();
        TensorType.Value valueType = tensor.type().valueType();
        sink.startArray();
        if (tensor instanceof MappedTensor mapped) {
            // Same order as cellIterator(), without creating a cell object for each cell
            mapped.cells().forEach((address, value) -> emitCell(address, value, dimensions, valueType, sink));
        } else {
            for (Iterator<Tensor.Cell> i = tensor.cellIterator(); i.hasNext(); ) {
                Tensor.Cell cell = i.next();
                emitCell(cell.getKey(), cell.getValue(), dimensions, valueType, sink);
            }
        }
        sink.endArray();
    }

    private void emitCell(TensorAddress address, double value, List<TensorType.Dimension> dimensions,
                          TensorType.Value valueType, DataSink sink) {
        sink.startObject();

        sink.fieldName("address");
        sink.startObject();
        for (int j = 0; j < address.size(); j++) {
            sink.fieldName(dimensions.get(j).name());
            sink.stringValue(address.label(j));
        }
        sink.endObject();

        sink.fieldName("value");
        emitValue(value, valueType, sink);
        sink.endObject();
    }

    private void emitSingleDimensionCells(MappedTensor tensor, DataSink sink)  {
        if (tensor.type().dimensions().size() != 1)
            throw new IllegalStateException("Single dimension encoding requires exactly one dimension");

        sink.startObject();
        tensor.cells().forEach((address, value) -> {
                sink.fieldName(address.label(0));
                emitValue(value, tensor.type().valueType(), sink);
            });
        sink.endObject();
    }

    private void emitDenseValues(IndexedTensor tensor, DataSink sink)  {
        sink.startArray();
        emitDenseValuesRecursive(tensor, sink, new long[tensor.dimensionSizes().dimensions()], 0);
        sink.endArray();
    }

    private void emitDenseValuesRecursive(IndexedTensor tensor, DataSink sink, long[] indexes, int dimension)  {
        DimensionSizes sizes = tensor.dimensionSizes();
        if (indexes.length == 0) {
            emitValue(tensor.get(0), tensor.type().valueType(), sink);
        } else {
            for (indexes[dimension] = 0; indexes[dimension] < sizes.size(dimension); ++indexes[dimension]) {
                if (dimension < (sizes.dimensions() - 1)) {
                    sink.startArray();
                    emitDenseValuesRecursive(tensor, sink, indexes, dimension + 1);
                    sink.endArray();
                } else {
                    emitValue(tensor.get(indexes), tensor.type().valueType(), sink);
                }
            }
        }
    }

    private void emitLabeledBlocks(MixedTensor tensor, DataSink sink)  {
        sink.startObject();
        TensorType denseSubType = tensor.type().indexedSubtype();
        for (var subspace : tensor.getInternalDenseSubspaces()) {
            String label = subspace.sparseAddress.label(0);
            sink.fieldName(label);
            if (options.hexForDensePart()) {
                sink.stringValue(asHexString(subspace.cells.length, denseSubType.valueType(),
                                             i -> subspace.cells[i], i -> (float) subspace.cells[i]));
            } else {
                IndexedTensor denseSubspace = IndexedTensor.Builder.of(denseSubType, subspace.cells).build();
                emitDenseValues(denseSubspace, sink);
            }
        }
        sink.endObject();
    }

    private void emitAddressedBlocks(MixedTensor tensor, DataSink sink)  {
        sink.startArray();
        var mappedDimensions = tensor.type().dimensions().stream()
                .filter(TensorType.Dimension::isMapped)
                .toList();
        TensorType denseSubType = tensor.type().indexedSubtype();

        for (var subspace : tensor.getInternalDenseSubspaces()) {
            sink.startObject();

            sink.fieldName("address");
            sink.startObject();
            for (int i = 0; i < mappedDimensions.size(); i++) {
                sink.fieldName(mappedDimensions.get(i).name());
                sink.stringValue(subspace.sparseAddress.label(i));
            }
            sink.endObject();

            sink.fieldName("values");
            if (options.hexForDensePart()) {
                sink.stringValue(asHexString(subspace.cells.length, denseSubType.valueType(),
                                             i -> subspace.cells[i], i -> (float) subspace.cells[i]));
            } else {
                IndexedTensor denseSubspace = IndexedTensor.Builder.of(denseSubType, subspace.cells).build();
                emitDenseValues(denseSubspace, sink);
            }
            sink.endObject();
        }
        sink.endArray();
    }

    private static void emitValue(double value, TensorType.Value valueType, DataSink sink)  {
        switch (valueType) {
            case DOUBLE:
                sink.doubleValue(value);
                break;
            case FLOAT:
            case BFLOAT16:
                sink.floatValue((float)value);
                break;
            case INT8:
                sink.byteValue((byte)value);
                break;
        }
    }

    // Hex encoding methods adapted from JsonFormat
    private static final byte[] hexDigits = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);

    private static byte[] asHexString(IndexedTensor tensor) {
        return asHexString(tensor.sizeAsInt(), tensor.type().valueType(),
                           i -> tensor.get(i), i -> tensor.getFloat(i));
    }

    private static byte[] asHexString(int denseSize, TensorType.Value cellType,
                                      java.util.function.Function<Integer, Double> dblSrc,
                                      java.util.function.Function<Integer, Float> fltSrc)
    {
        int nibblesPerCell = switch (cellType) {
            case DOUBLE   -> 16;
            case FLOAT    -> 8;
            case BFLOAT16 -> 4;
            case INT8     -> 2;
        };
        byte[] result = new byte[nibblesPerCell * denseSize];
        int idx = 0;
        for (int i = 0; i < denseSize; i++) {
            long bits = switch (cellType) {
                case DOUBLE   -> Double.doubleToRawLongBits(dblSrc.apply(i));
                case FLOAT    -> Float.floatToRawIntBits(fltSrc.apply(i));
                case BFLOAT16 -> Float.floatToRawIntBits(fltSrc.apply(i)) >>> 16;
                case INT8     -> fltSrc.apply(i).byteValue();
            };
            for (int nibble = nibblesPerCell; nibble-- > 0; ) {
                int digit = (int) (bits >> (4 * nibble)) & 0xF;
                result[idx++] = hexDigits[digit];
            }
        }
        if (idx != result.length) {
            throw new IllegalStateException("Did not fill result["+result.length+"], final idx=" + idx);
        }
        return result;
    }

    private void wrapStart(DataSink sink) {
        if (wrapAndType) {
            sink.startObject();
        }
    }
    private void wrapEnd(DataSink sink) {
        if (wrapAndType) {
            sink.endObject();
        }
    }
    private void startField(String fieldName, DataSink sink) {
        if (wrapAndType) {
            sink.fieldName(fieldName);
        }
    }
}
