// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.document.datatypes;

import com.yahoo.document.DataType;
import com.yahoo.document.Field;
import com.yahoo.document.TensorDataType;
import com.yahoo.document.serialization.FieldReader;
import com.yahoo.document.serialization.FieldWriter;
import com.yahoo.document.serialization.XmlStream;
import com.yahoo.io.GrowableByteBuffer;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorType;
import com.yahoo.tensor.serialization.TypedBinaryFormat;

import java.util.Optional;

/**
 * Field value class that wraps a tensor.
 *
 * @author Geir Storli
 */
public class TensorFieldValue extends FieldValue {

    private Optional<Tensor> tensor;

    private Optional<byte[]> serializedTensor;

    private Optional<TensorDataType> dataType;

    /**
     * Create an empty tensor field value where the tensor type is not yet known.
     *
     * The tensor (and tensor type) can later be assigned with assignTensor().
     */
    public TensorFieldValue() {
        this.dataType = Optional.empty();
        this.serializedTensor = Optional.empty();
        this.tensor = Optional.empty();
    }

    /** Create an empty tensor field value for the given tensor type */
    public TensorFieldValue(TensorType type) {
        this.dataType = Optional.of(new TensorDataType(type));
        this.serializedTensor = Optional.empty();
        this.tensor = Optional.empty();
    }

    /** Create a tensor field value containing the given tensor */
    public TensorFieldValue(Tensor tensor) {
        this.dataType = Optional.of(new TensorDataType(tensor.type()));
        this.serializedTensor = Optional.empty();
        this.tensor = Optional.of(tensor);
    }

    private void lazyDeserialize() {
        if (tensor.isEmpty() && serializedTensor.isPresent()) {
            var deserialized = TypedBinaryFormat.decode(Optional.empty(), GrowableByteBuffer.wrap(serializedTensor.get()));
            assignTensor(Optional.of(deserialized), serializedTensor, true);
        }
    }

    public Optional<Tensor> getTensor() {
        lazyDeserialize();
        return tensor;
    }

    public Optional<TensorType> getTensorType() {
        if (! dataType.isPresent()) {
            lazyDeserialize();
        }
        return dataType.isPresent() ? Optional.of(dataType.get().getTensorType()) : Optional.empty();
    }

    @Override
    public TensorDataType getDataType() {
        return dataType.get();
    }

    @Override
    public String toString() {
        var t = getTensor();
        if (t.isPresent()) {
            return t.get().toString();
        } else {
            return "null";
        }
    }

    @Override
    @Deprecated
    public void printXml(XmlStream xml) {
        // TODO (geirst)
    }

    @Override
    public void clear() {
        tensor = Optional.empty();
        serializedTensor = Optional.empty();
    }

    @Override
    public void assign(Object value) {
        if (value == null) {
            assignTensor(Optional.empty(), Optional.empty(), false);
        } else if (value instanceof Tensor) { // Don't autocast on programmatic assign
            assignTensor(Optional.of((Tensor)value), Optional.empty(), false);
        } else if (value instanceof TensorFieldValue tensorValue) {
            assignTensor(tensorValue.tensor, tensorValue.serializedTensor, true);
        } else {
            throw new IllegalArgumentException("Expected class '" + getClass().getName() + "', got '" +
                                               value.getClass().getName() + "'.");
        }
    }

    private boolean shouldCast(Optional<Tensor> tensorValue) {
        return dataType.isPresent()
               && tensorValue.isPresent()
               && !dataType.get().getTensorType().equals(tensorValue.get().type())
               && tensorValue.get().type().isAssignableTo(dataType.get().getTensorType(), true);
    }

    /** For internal use only. */
    // NOTE: No type checking, may be used to assign a tensor of an incorrect type.
    public void assignSerializedTensor(byte[] data) {
        serializedTensor = Optional.of(data);
        tensor = Optional.empty();
    }

    public Optional<byte[]> getSerializedTensor() {
        if (serializedTensor.isPresent()) {
            return serializedTensor;
        } else if (tensor.isPresent()) {
            serializedTensor = Optional.of(TypedBinaryFormat.encode(tensor.get()));
        }
        return serializedTensor;
    }

    public void assignTensor(Optional<Tensor> tensor) {
        assignTensor(tensor, Optional.empty(), false);
    }

    /**
     * Assigns the given tensor to this field value.
     * The tensor type is also set from the given tensor if it was not set before.
     *
     * @param tensor the tensor to assign, or empty to assign empty
     * @param serializedTensor the serialized form of the given tensor, or empty if not available
     * @param autocast whether the tensor may be cast'ed to the wanted type if needed and permissible
     */
    private void assignTensor(Optional<Tensor> tensor, Optional<byte[]> serializedTensor, boolean autocast) {
        if (autocast && shouldCast(tensor)) {
            this.tensor = Optional.of(tensor.get().cellCast(dataType.get().getTensorType().valueType()));
            this.serializedTensor = Optional.empty(); // Throw away uncasted serialized form
            assignTypeFrom(this.tensor, true);
        }
        else { // Assign directly or fail
            this.tensor = tensor;
            this.serializedTensor = serializedTensor;
            assignTypeFrom(this.tensor, false);
        }
    }

    private void assignTypeFrom(Optional<Tensor> newTensor, boolean withCasting) {
        if (newTensor.isEmpty()) return;
        TensorType newType = newTensor.get().type();
        if (dataType.isEmpty()) {
            this.dataType = Optional.of(new TensorDataType(newType));
        }
        TensorType currentType = dataType.get().getTensorType();
        if (!newType.isAssignableTo(currentType, withCasting))
            throw new IllegalArgumentException("Type mismatch: Cannot assign tensor of type " + newType + " to field of type " + currentType);
    }

    @Override
    public boolean isDirectlyAssignableTo(DataType type) {
        if (!super.isDirectlyAssignableTo(type)) return false;
        if (!(type instanceof TensorDataType tensorType)) return false;
        if (getTensorType().isEmpty()) return true;
        if (!tensorType.getTensorType().equals(getTensorType().get())) return false;
        return true;
    }

    @Override
    public void serialize(Field field, FieldWriter writer) {
        writer.write(field, this);
    }

    @Override
    public void deserialize(Field field, FieldReader reader) {
        reader.read(field, this);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if ( ! (o instanceof TensorFieldValue other)) return false;

        if ( ! getTensorType().equals(other.getTensorType())) return false;
        if ( ! getTensor().equals(other.getTensor())) return false;
        return true;
    }

    @Override
    public Object getWrappedValue() {
        return getTensor().orElse(null);
    }

}
