// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.rendering;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonFactoryBuilder;
import com.fasterxml.jackson.core.SerializableString;
import com.fasterxml.jackson.core.io.CharacterEscapes;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.yahoo.data.access.Inspector;
import com.yahoo.data.access.simple.JsonRender;
import com.yahoo.data.access.simple.Value;
import com.yahoo.slime.Slime;
import com.yahoo.slime.SlimeUtils;
import com.yahoo.test.json.Jackson;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.stream.IntStream;

import static com.fasterxml.jackson.databind.SerializationFeature.FLUSH_AFTER_WRITE_VALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author johsol
 */
public class JsonGeneratorDataSinkTest {

    private static final JsonFactory FACTORY = new JsonFactory();

    private static JsonFactory createGeneratorFactory() {
        return Jackson.createMapper(new JsonFactoryBuilder()
                        .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(Integer.MAX_VALUE).build()))
                .disable(FLUSH_AFTER_WRITE_VALUE).getFactory();
    }

    /**
     * Gathers json produced by JsonGenerator.
     */
    static class SlimeOutputStream extends ByteArrayOutputStream {
        Slime toSlime() {
            return SlimeUtils.jsonToSlime(toString(StandardCharsets.UTF_8));
        }
    }

    private void assertSlime(Slime expected, Slime actual) {
        assertTrue(expected.get().equalTo(actual.get()),
                () -> "Expected " + SlimeUtils.toJson(expected) +
                        " but got " + SlimeUtils.toJson(actual));
    }

    /** Names that are cached and names that must be escaped or are too long to cache. */
    private static final List<String> FIELD_NAMES = List.of(
            "plain", "with space", "", "quote\"name", "back\\slash", "a/b", "tab\tname", "\u0001",
            "æøå", "emoji\uD83D\uDE00", "x".repeat(64), "x".repeat(65));

    @Test
    public void cachedFieldNamesAreWrittenLikePlainFieldNames() throws IOException {
        var factory = createGeneratorFactory();
        assertEquals(writeNamesWithGenerator(factory, FIELD_NAMES), writeNamesWithSink(factory, FIELD_NAMES));
    }

    @Test
    public void fieldNamesBeyondTheCacheLimitAreWrittenLikePlainFieldNames() throws IOException {
        var factory = createGeneratorFactory();
        List<String> names = IntStream.range(0, 300).mapToObj(i -> "name" + i).toList();
        assertEquals(writeNamesWithGenerator(factory, names), writeNamesWithSink(factory, names));
    }

    @Test
    public void customCharacterEscapesAreUsedForFieldNames() throws IOException {
        var factory = createGeneratorFactory();
        factory.setCharacterEscapes(new EscapeLetterA());
        String written = writeNamesWithSink(factory, List.of("abc"));
        assertTrue(written.contains("\\u0061bc"), written);
        assertEquals(writeNamesWithGenerator(factory, List.of("abc")), written);
    }

    @Test
    public void onlyShortPrintableAsciiNamesNeedNoEscaping() {
        assertTrue(JsonGeneratorDataSink.needsNoEscaping(""));
        assertTrue(JsonGeneratorDataSink.needsNoEscaping("with space and tilde ~"));
        assertTrue(JsonGeneratorDataSink.needsNoEscaping("x".repeat(64)));
        assertFalse(JsonGeneratorDataSink.needsNoEscaping("x".repeat(65)));
        assertFalse(JsonGeneratorDataSink.needsNoEscaping("quote\""));
        assertFalse(JsonGeneratorDataSink.needsNoEscaping("back\\slash"));
        assertFalse(JsonGeneratorDataSink.needsNoEscaping("a/b"));
        assertFalse(JsonGeneratorDataSink.needsNoEscaping("\u001f"));
        assertFalse(JsonGeneratorDataSink.needsNoEscaping("\u007f"));
        assertFalse(JsonGeneratorDataSink.needsNoEscaping("æ"));
    }

    @Test
    public void sinkWithoutCacheUsesTheGeneratorsQuoteCharacter() throws IOException {
        var factory = new JsonFactoryBuilder().quoteChar('\'').build();
        var out = new ByteArrayOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        var sink = new JsonGeneratorDataSink(gen);
        sink.startObject();
        sink.fieldName("O'Reilly");
        sink.longValue(1);
        sink.endObject();
        gen.flush();
        assertEquals("{'O\\u0027Reilly':1}", out.toString(StandardCharsets.UTF_8));
    }

    /** Writes each name twice, so the second write of a cached name uses the cache. */
    private static String writeNamesWithSink(JsonFactory factory, List<String> names) throws IOException {
        var out = new ByteArrayOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        var sink = JsonGeneratorDataSink.withFieldNameCache(gen, false);
        sink.startObject();
        for (int round = 0; round < 2; round++) {
            for (String name : names) {
                sink.fieldName(name);
                sink.longValue(round);
            }
        }
        sink.endObject();
        gen.flush();
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String writeNamesWithGenerator(JsonFactory factory, List<String> names) throws IOException {
        var out = new ByteArrayOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        gen.writeStartObject();
        for (int round = 0; round < 2; round++) {
            for (String name : names) {
                gen.writeFieldName(name);
                gen.writeNumber(round);
            }
        }
        gen.writeEndObject();
        gen.flush();
        return out.toString(StandardCharsets.UTF_8);
    }

    /** Escapes the letter 'a' as a unicode escape, on top of the standard JSON escapes. */
    private static class EscapeLetterA extends CharacterEscapes {
        private final int[] escapes = standardAsciiEscapesForJSON();
        EscapeLetterA() { escapes['a'] = ESCAPE_STANDARD; }
        @Override public int[] getEscapeCodesForAscii() { return escapes; }
        @Override public SerializableString getEscapeSequence(int ch) { return null; }
    }

    @Test
    public void testGenerateObject() throws IOException {
        var factory = createGeneratorFactory();
        var out = new SlimeOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        var sink = new JsonGeneratorDataSink(gen);

        sink.startObject();
        sink.fieldName("my_long");
        sink.longValue(8);
        sink.fieldName("my_bool");
        sink.booleanValue(true);
        sink.fieldName("my_empty");
        sink.emptyValue();
        sink.fieldName("my_string");
        sink.stringValue("some_string");
        sink.fieldName("my_double");
        sink.doubleValue(3.14);
        sink.endObject();

        gen.flush();

        var expected = SlimeUtils.jsonToSlime("{ my_long: 8," +
                                              "  my_bool: true," +
                                              "  my_empty: null," +
                                              "  my_string: 'some_string'," +
                                              "  my_double: 3.14 }");
        assertSlime(expected, out.toSlime());
    }

    @Test
    public void testGenerateArray() throws IOException {
        var factory = createGeneratorFactory();
        var out = new SlimeOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        var sink = new JsonGeneratorDataSink(gen);

        sink.startArray();
        sink.longValue(8);
        sink.booleanValue(true);
        sink.emptyValue();
        sink.stringValue("my_string");
        sink.doubleValue(3.14);
        sink.endArray();

        gen.flush();

        assertSlime(SlimeUtils.jsonToSlime("[ 8, true, null, 'my_string', 3.14 ]"), out.toSlime());
    }

    @Test
    public void testGenerateComplexObject() throws IOException {
        var factory = createGeneratorFactory();
        var out = new SlimeOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        var sink = new JsonGeneratorDataSink(gen);

        sink.startObject();

        // utf16 field name, array value
        sink.fieldName("numbers", null);
        sink.startArray();
        sink.longValue(1);
        sink.longValue(2);
        sink.longValue(3);
        sink.endArray();

        // utf8 field name, nested object
        sink.fieldName(null, "nested".getBytes(StandardCharsets.UTF_8));
        sink.startObject();
        sink.fieldName("flag", null);
        sink.booleanValue(true);

        sink.fieldName(null, "text".getBytes(StandardCharsets.UTF_8));
        sink.stringValue(null, "æøå".getBytes(StandardCharsets.UTF_8));
        sink.endObject();

        sink.endObject();

        gen.flush();

        var expected = SlimeUtils.jsonToSlime(
                "{ " +
                "  numbers: [1, 2, 3]," +
                "  nested: { flag: true, text: 'æøå' }" +
                "}"
        );
        assertSlime(expected, out.toSlime());
    }

    @Test
    public void testGenerateComplexArray() throws IOException {
        var factory = createGeneratorFactory();
        var out = new SlimeOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        var sink = new JsonGeneratorDataSink(gen);

        sink.startArray();

        // First element: object
        sink.startObject();
        sink.fieldName("id", null);
        sink.longValue(1);
        sink.fieldName("label", null);
        sink.stringValue("first", null);
        sink.endObject();

        // Second element: primitives
        sink.longValue(42);
        sink.booleanValue(false);

        // Third element: nested array
        sink.startArray();
        sink.stringValue("a", null);
        sink.stringValue("b", null);
        sink.endArray();

        sink.endArray();

        gen.flush();

        var expected = SlimeUtils.jsonToSlime(
                "[" +
                        "  { id: 1, label: 'first' }," +
                        "  42," +
                        "  false," +
                        "  [ 'a', 'b' ]" +
                        "]"
        );
        assertSlime(expected, out.toSlime());
    }

    @Test
    public void testGenerateLongVariations() throws IOException {
        var factory = createGeneratorFactory();
        var out = new SlimeOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        var sink = new JsonGeneratorDataSink(gen);

        sink.startArray();
        sink.byteValue((byte) 1);
        sink.shortValue((short) 2);
        sink.intValue(3);
        sink.longValue(4L);
        sink.endArray();

        gen.flush();

        var expected = SlimeUtils.jsonToSlime("[ 1, 2, 3, 4 ]");
        assertSlime(expected, out.toSlime());
    }

    @Test
    public void testGenerateDoubleVariations() throws IOException {
        var factory = createGeneratorFactory();
        var out = new SlimeOutputStream();
        var gen = factory.createGenerator(out, JsonEncoding.UTF8);
        var sink = new JsonGeneratorDataSink(gen);

        sink.startArray();
        sink.doubleValue(1.5);
        sink.floatValue(2.5f);
        sink.endArray();

        gen.flush();

        var expected = SlimeUtils.jsonToSlime("[ 1.5, 2.5 ]");
        assertSlime(expected, out.toSlime());
    }

    @Test
    public void testBase64PathMatchesOldPath() throws Exception {
        assertPathMatchesOldPath(true);
    }

    @Test
    public void testHexPathMatchesOldPath() throws Exception {
        assertPathMatchesOldPath(false);
    }

    /**
     * Tests that the new path using sinks matches the old path where we used the WithBase64 class to handle
     * encoding of binary data.
     */
    private void assertPathMatchesOldPath(boolean enableRawAsBase64) throws Exception {
        var input = new byte[]{ (byte)0xDE, (byte)0xAD, (byte)0xBE, (byte)0xEF };

        // if base64 disabled, we expect: "{ bin: '0xDEADBEEF' }"
        var obj = new Value.ObjectValue();
        obj.put("bin", new Value.DataValue(input));

        String oldPathJson = WithBase64.toJsonString(obj, enableRawAsBase64);
        String newPathJson = renderViaSink(obj, enableRawAsBase64);

        assertSlime(SlimeUtils.jsonToSlime(oldPathJson), SlimeUtils.jsonToSlime(newPathJson));
    }

    static class WithBase64 extends JsonRender.StringEncoder {
        private final static Base64.Encoder encoder = Base64.getEncoder();
        @Override
        protected void encodeDATA(byte[] value) {
            var s = encoder.encodeToString(value);
            encodeSTRING(s);
        }
        WithBase64() {
            super(new StringBuilder(), true);
        }
        static String toJsonString(Inspector obj, boolean enableRawAsBase64) {
            JsonRender.StringEncoder encoder = enableRawAsBase64
                    ? new WithBase64()
                    : new JsonRender.StringEncoder(new StringBuilder(), true);
            encoder.encode(obj);
            return encoder.target().toString();
        }
    }

    private String renderViaSink(Value.ObjectValue obj, boolean enableRawAsBase64) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gen = FACTORY.createGenerator(out, JsonEncoding.UTF8)) {
            obj.emit(new JsonGeneratorDataSink(gen, enableRawAsBase64));
            gen.flush();
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    public void testFieldNameFromPrimitive() throws IOException {
        var out = new SlimeOutputStream();
        var gen = createGeneratorFactory().createGenerator(out, JsonEncoding.UTF8);
        var sink = new JsonGeneratorDataSink(gen, false);

        sink.startObject();
        sink.fieldNameFromPrimitive(new Value.StringValue("strKey"));
        sink.longValue(1);
        sink.fieldNameFromPrimitive(new Value.LongValue(42));
        sink.longValue(2);
        sink.fieldNameFromPrimitive(new Value.DoubleValue(3.14));
        sink.longValue(3);
        sink.fieldNameFromPrimitive(new Value.BoolValue(true));
        sink.longValue(4);
        sink.fieldNameFromPrimitive(new Value.DataValue(new byte[]{(byte)0xAB, (byte)0xCD}));
        sink.longValue(5);
        sink.endObject();
        gen.flush();

        assertSlime(SlimeUtils.jsonToSlime("{ strKey:1, '42':2, '3.14':3, 'true':4, '0xABCD':5 }"), out.toSlime());

        var out2 = new SlimeOutputStream();
        var gen2 = createGeneratorFactory().createGenerator(out2, JsonEncoding.UTF8);
        var sink2 = new JsonGeneratorDataSink(gen2, true);
        sink2.startObject();
        sink2.fieldNameFromPrimitive(new Value.DataValue(new byte[]{(byte)0xAB, (byte)0xCD}));
        sink2.longValue(1);
        sink2.endObject();
        gen2.flush();
        assertSlime(SlimeUtils.jsonToSlime("{ 'q80=':1 }"), out2.toSlime());

        assertThrows(IllegalArgumentException.class, () -> sink.fieldNameFromPrimitive(new Value.ArrayValue()));
    }

}
