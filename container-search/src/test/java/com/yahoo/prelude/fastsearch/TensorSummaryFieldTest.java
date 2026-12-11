// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.fastsearch;

import com.yahoo.data.access.Inspector;
import com.yahoo.data.access.slime.SlimeAdapter;
import com.yahoo.search.result.Hit;
import com.yahoo.search.schema.DocumentSummary;
import com.yahoo.slime.Slime;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.serialization.TypedBinaryFormat;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests how FastHit hands tensor summary fields to a raw field consumer: in binary form first,
 * and decoded when the consumer declines.
 *
 * @author odosk
 */
public class TensorSummaryFieldTest {

    private static final Tensor tensor = Tensor.from("tensor(x{},y{}):{{x:a,y:b}:1}");

    @Test
    void consumerThatTakesBinaryTensorsGetsOnlyTheBinaryForm() {
        var consumer = new RecordingConsumer(true);
        hitWithTensor(new DocsumDefinition(summaryWithTensorField())).forEachFieldAsRaw(consumer);
        assertEquals(List.of("binary t"), consumer.calls);
    }

    @Test
    void consumerThatDeclinesGetsTheDecodedTensor() {
        var consumer = new RecordingConsumer(false);
        hitWithTensor(new DocsumDefinition(summaryWithTensorField())).forEachFieldAsRaw(consumer);
        assertEquals(List.of("binary t", "value t " + tensor), consumer.calls);
    }

    @Test
    void tensorFieldSubclassConvertsAsBefore() {
        // A subclass of TensorField may convert differently, so it is not offered in binary form
        DocsumField redacting = new TensorField("t") {
            @Override public Object convert(Inspector value) { return "redacted"; }
        };
        var definition = new DocsumDefinition(summaryWithTensorField()) {
            @Override public Map<String, DocsumField> fields() { return Map.of("t", redacting); }
        };
        var consumer = new RecordingConsumer(true);
        hitWithTensor(definition).forEachFieldAsRaw(consumer);
        assertEquals(List.of("value t redacted"), consumer.calls);
    }

    private static DocumentSummary summaryWithTensorField() {
        return new DocumentSummary.Builder("default").add(new DocumentSummary.Field("t", "tensor")).build();
    }

    private static FastHit hitWithTensor(DocsumDefinition definition) {
        Slime slime = new Slime();
        slime.setObject().setData("t", TypedBinaryFormat.encode(tensor));
        FastHit hit = new FastHit("id:test:test::1", 1.0);
        hit.addSummary(definition, new SlimeAdapter(slime.get()));
        return hit;
    }

    /** Records each call, and takes tensors in binary form if told to. */
    private static class RecordingConsumer implements Hit.RawUtf8Consumer {

        final List<String> calls = new ArrayList<>();
        private final boolean takesBinaryTensors;

        RecordingConsumer(boolean takesBinaryTensors) { this.takesBinaryTensors = takesBinaryTensors; }

        @Override
        public boolean acceptTensorBinary(String name, byte[] data) {
            calls.add("binary " + name);
            return takesBinaryTensors;
        }

        @Override
        public void accept(String name, Object value) { calls.add("value " + name + " " + value); }

        @Override
        public void accept(String name, byte[] utf8Data, int offset, int length) { calls.add("utf8 " + name); }

    }

}
