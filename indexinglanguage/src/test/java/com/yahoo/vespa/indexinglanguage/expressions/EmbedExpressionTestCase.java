// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.indexinglanguage.expressions;

import com.yahoo.document.ArrayDataType;
import com.yahoo.document.DataType;
import com.yahoo.document.datatypes.Array;
import com.yahoo.document.datatypes.FieldValue;
import com.yahoo.document.datatypes.IntegerFieldValue;
import com.yahoo.document.datatypes.Raw;
import com.yahoo.document.datatypes.StringFieldValue;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.simple.SimpleLinguistics;
import com.yahoo.vespa.indexinglanguage.SimpleTestAdapter;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.yahoo.language.process.Embedder.Modality.IMAGE;
import static com.yahoo.language.process.Embedder.Modality.TEXT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * @author glebashnik
 */
public class EmbedExpressionTestCase {

    @Test
    public void testArrayOfAnyIsOnlyAcceptedWhenItIsMultipart() {
        var context = new TypeContext(new SimpleTestAdapter());
        embedExpression().setInputType(new MultipartDataType(List.of(DataType.STRING, DataType.RAW)), context);

        var e = assertThrows(VerificationException.class,
                             () -> embedExpression().setInputType(new ArrayDataType(AnyDataType.instance), context));
        assertTrue(e.getMessage(),
                   e.getMessage().contains("This requires either a string, raw or array<string> input type, " +
                                           "or a string and a raw separated by a comma, but got Array<any>"));
    }

    @Test
    public void testPartsMustBeOneStringAndOneRawWhenFed() {
        // The type of a part may only be known when the document is fed
        var e = assertThrows(IllegalArgumentException.class,
                             () -> embedExpression().execute(contextWithParts(new Raw(new byte[] { 1 }), new Raw(new byte[] { 2 }))));
        assertEquals("The parts to embed must be one string and one raw, but got 2 parts: [raw, raw]", e.getMessage());

        e = assertThrows(IllegalArgumentException.class,
                         () -> embedExpression().execute(contextWithParts(new StringFieldValue("a"), new StringFieldValue("b"))));
        assertEquals("The parts to embed must be one string and one raw, but got 2 parts: [string, string]", e.getMessage());

        e = assertThrows(IllegalArgumentException.class,
                         () -> embedExpression().execute(contextWithParts(new IntegerFieldValue(1), new Raw(new byte[] { 2 }))));
        assertEquals("The parts to embed must be one string and one raw, but got 2 parts: [int, raw]", e.getMessage());

        e = assertThrows(IllegalArgumentException.class,
                         () -> embedExpression().execute(contextWithParts(new StringFieldValue("a"), new Raw(new byte[] { 2 }),
                                                                          new StringFieldValue("b"))));
        assertEquals("The parts to embed must be one string and one raw, but got 3 parts: [string, raw, string]", e.getMessage());
    }

    @Test
    public void testEmbedderInputModalitiesFollowInputType() {
        assertEquals(Optional.empty(), embedExpression().embedderInputModalities()); // Not verified
        assertEquals(Optional.of(Set.of(TEXT)), modalitiesOf(DataType.STRING));
        assertEquals(Optional.of(Set.of(IMAGE)), modalitiesOf(DataType.RAW));
        assertEquals(Optional.of(Set.of(TEXT)), modalitiesOf(new ArrayDataType(DataType.STRING)));
        assertEquals(Optional.of(Set.of(TEXT, IMAGE)), modalitiesOf(new MultipartDataType(List.of(DataType.RAW, DataType.STRING))));
        assertEquals(Optional.empty(), modalitiesOf(new MultipartDataType(Arrays.asList(DataType.STRING, null))));
        assertEquals(Optional.empty(), modalitiesOf(new MultipartDataType(List.of(DataType.STRING, AnyDataType.instance))));
    }

    private static Optional<Set<Embedder.Modality>> modalitiesOf(DataType inputType) {
        var embed = embedExpression();
        embed.setInputType(inputType, new TypeContext(new SimpleTestAdapter()));
        return embed.embedderInputModalities();
    }

    private static ExecutionContext contextWithParts(FieldValue... values) {
        Array<FieldValue> parts = new Array<>(new ArrayDataType(AnyDataType.instance));
        for (FieldValue value : values)
            parts.add(value);
        return new ExecutionContext(new SimpleTestAdapter()).setCurrentValue(parts);
    }

    private static EmbedExpression embedExpression() {
        var embedders = new Components.Map<Embedder>(Map.of("emb1", new Embedder.FailingEmbedder()), Embedder.FailingEmbedder::new);
        return new EmbedExpression(new SimpleLinguistics(), embedders, "emb1", List.of());
    }

}
