// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.document.datatypes;

import com.yahoo.document.Document;
import com.yahoo.document.DocumentType;
import com.yahoo.document.TensorDataType;
import com.yahoo.io.GrowableByteBuffer;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorType;
import com.yahoo.tensor.serialization.TypedBinaryFormat;
import com.yahoo.yolean.Exceptions;
import org.junit.Test;
import java.util.Optional;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;


/**
 * @author geirst
 */
public class TensorFieldValueTestCase {

    private static TensorFieldValue createFieldValue(String tensorString) {
        return new TensorFieldValue(Tensor.from(tensorString));
    }

    @Test
    public void differentFieldValueTypesAreNotEqual() {
        assertNotEquals(createFieldValue("{{x:0}:2.0}"), new IntegerFieldValue(5));
    }

    @Test
    public void differentTensorTypesWithEmptyValuesAreNotEqual() {
        TensorFieldValue field1 = new TensorFieldValue(new TensorType.Builder().mapped("x").build());
        TensorFieldValue field2 = new TensorFieldValue(new TensorType.Builder().indexed("y").build());
        assertNotEquals(field1, field2);
    }

    @Test
    public void differentTensorValuesAreNotEqual() {
        TensorFieldValue field1 = createFieldValue("{{x:0}:2.0}");
        TensorFieldValue field2 = createFieldValue("{{x:0}:3.0}");
        assertNotEquals(field1, field2);
        assertNotEquals(new TensorFieldValue(TensorType.empty), field1);
    }

    @Test
    public void sameTensorValueIsEqual() {
        Tensor tensor = Tensor.from("{{x:0}:2.0}");
        TensorFieldValue field1 = new TensorFieldValue(tensor);
        TensorFieldValue field2 = new TensorFieldValue(tensor);
        assertEquals(field1, field1);
        assertEquals(field1, field2);
        assertEquals(field1, createFieldValue("{{x:0}:2.0}"));
    }

    @Test
    public void toStringWorks() {
        TensorFieldValue field1 = createFieldValue("{{x:0}:2.0}");
        assertEquals("tensor(x{}):{0:2.0}", field1.toString());
        TensorFieldValue field2 = new TensorFieldValue(TensorType.fromSpec("tensor(x{})"));
        assertEquals("null", field2.toString());
    }

    @Test
    public void serializationHappens() {
        TensorFieldValue orig = createFieldValue("{{x:0}:2.0}");
        assertEquals("tensor(x{}):{0:2.0}", orig.toString());
        assertNotNull(orig.getWrappedValue());
        Optional<byte[]> serializedBytes = orig.getSerializedTensor();
        assertTrue(serializedBytes.isPresent());
        Optional<byte[]> otherSerialized = orig.getSerializedTensor();
        assertTrue(otherSerialized.isPresent());
        assertSame(serializedBytes.get(), otherSerialized.get());

        TensorFieldValue copy = new TensorFieldValue();
        assertTrue(copy.getSerializedTensor().isEmpty());
        copy.assignSerializedTensor(serializedBytes.get());
        assertFalse(copy.getSerializedTensor().isEmpty());
        otherSerialized = copy.getSerializedTensor();
        assertSame(serializedBytes.get(), otherSerialized.get());

        copy = new TensorFieldValue();
        assertTrue(copy.getTensorType().isEmpty());
        copy.assignSerializedTensor(serializedBytes.get());
        assertFalse(copy.getTensorType().isEmpty());
        assertEquals(copy.getTensorType().get(), orig.getTensorType().get());

        copy = new TensorFieldValue();
        assertTrue(copy.getTensor().isEmpty());
        copy.assignSerializedTensor(serializedBytes.get());
        assertFalse(copy.getTensor().isEmpty());

        copy = new TensorFieldValue();
        assertTrue(copy.getTensor().isEmpty());
        copy.assignSerializedTensor(serializedBytes.get());
        assertFalse(copy.getTensor().isEmpty());
        assertEquals(copy.getTensor().get(), orig.getTensor().get());

        copy = new TensorFieldValue();
        assertNull(copy.getWrappedValue());
        copy.assignSerializedTensor(serializedBytes.get());
        assertNotNull(copy.getWrappedValue());
        assertEquals(copy.getWrappedValue(), orig.getWrappedValue());
    }

    @Test
    public void assignConvertsFloatTensorToBfloat16Tensor() {
        TensorFieldValue target = new TensorFieldValue(TensorType.fromSpec("tensor<bfloat16>(x[2])"));
        target.assign(new TensorFieldValue(Tensor.from("tensor<float>(x[2]):[1.25,2.5]")));

        assertEquals(Optional.of(TensorType.fromSpec("tensor<bfloat16>(x[2])")), target.getTensorType());
        assertEquals(Optional.of(Tensor.from("tensor<bfloat16>(x[2]):[1.25,2.5]")), target.getTensor());
    }

    @Test
    public void assignConvertsSerializedFloatTensorToBfloat16Tensor() {
        Tensor sourceTensor = Tensor.from("tensor<float>(x[2]):[1.25,2.5]");
        TensorFieldValue serializedSource = new TensorFieldValue(sourceTensor.type());
        serializedSource.assignSerializedTensor(new TensorFieldValue(sourceTensor).getSerializedTensor().get());

        TensorFieldValue target = new TensorFieldValue(TensorType.fromSpec("tensor<bfloat16>(x[2])"));
        target.assign(serializedSource);

        assertEquals(Optional.of(TensorType.fromSpec("tensor<bfloat16>(x[2])")), target.getTensorType());
        assertEquals(Optional.of(Tensor.from("tensor<bfloat16>(x[2]):[1.25,2.5]")), target.getTensor());
    }

    @Test
    public void fieldOfDifferentFloatTypesAreAutoconverted() {
        assertAutoconverted("double",   "double");
        assertAutoconverted("double",   "float");
        assertAutoconverted("double",   "bfloat16");
        assertAutoconverted("double",   "double");
        assertAutoconverted("float",    "double");
        assertAutoconverted("float",    "bfloat16");
        assertAutoconverted("bfloat16", "float");
        assertAutoconverted("bfloat16", "double");
        assertAutoconverted("int8",      "double");
        assertAutoconverted("int8",      "float");
        assertAutoconverted("int8",      "bfloat16");
        assertIncompatible("double",     "int8");
        assertIncompatible("float",      "int8");
        assertIncompatible("bfloat16",   "int8");
    }

    public void assertAutoconverted(String from, String to) {
        Tensor input = Tensor.from("tensor<" + from + ">(x[2]):[1.25,2.5]");
        Tensor output = Tensor.from("tensor<" + to + ">(x[2]):[1.25,2.5]");
        DocumentType type = new DocumentType("test");
        type.addField("embedding", new TensorDataType(output.type()));
        Document doc = new Document(type, "id:ns:test::1");
        TensorFieldValue inputField = new TensorFieldValue(input);
        doc.setFieldValue("embedding", inputField);
        TensorFieldValue outputField = (TensorFieldValue)doc.getFieldValue("embedding");

        if (from.equals(to)) {
            assertSame(inputField, outputField);
            assertSame(inputField.getSerializedTensor().get(), outputField.getSerializedTensor().get());
        }
        assertEquals(output.type(), outputField.getDataType().getTensorType());
        assertEquals(Optional.of(output), outputField.getTensor());
        assertEquals(Optional.of(output.type()), outputField.getTensorType());
        assertArrayEquals(TypedBinaryFormat.encode(output), outputField.getSerializedTensor().get());
    }

    public void assertIncompatible(String from, String to) {
        Tensor input = Tensor.from("tensor<" + from + ">(x[2]):[1.25,2.5]");
        Tensor output = Tensor.from("tensor<" + to + ">(x[2]):[1.25,2.5]");
        DocumentType type = new DocumentType("test");
        type.addField("embedding", new TensorDataType(output.type()));
        Document doc = new Document(type, "id:ns:test::1");
        TensorFieldValue inputField = new TensorFieldValue(input);
        try {
            doc.setFieldValue("embedding", inputField);
            fail("Expected exception");
        }
        catch (IllegalArgumentException e) {
            assertEquals("Type mismatch: Cannot assign tensor " +
                         "of type " + input.type() + " to field of type " + output.type(),
                         Exceptions.toMessageString(e));
        }
    }

}
