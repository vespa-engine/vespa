// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.indexinglanguage;

import com.yahoo.document.ArrayDataType;
import com.yahoo.document.DataType;
import com.yahoo.document.Document;
import com.yahoo.document.DocumentType;
import com.yahoo.document.DocumentUpdate;
import com.yahoo.document.Field;
import com.yahoo.document.TensorDataType;
import com.yahoo.document.datatypes.FieldValue;
import com.yahoo.document.datatypes.Raw;
import com.yahoo.document.datatypes.StringFieldValue;
import com.yahoo.document.datatypes.TensorFieldValue;
import com.yahoo.document.update.FieldUpdate;
import com.yahoo.language.Language;
import com.yahoo.language.detect.Detection;
import com.yahoo.language.detect.Detector;
import com.yahoo.language.detect.Hint;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.simple.SimpleLinguistics;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorType;
import com.yahoo.vespa.indexinglanguage.expressions.Expression;
import com.yahoo.vespa.indexinglanguage.expressions.InputExpression;
import com.yahoo.vespa.indexinglanguage.expressions.InvalidInputException;
import com.yahoo.vespa.indexinglanguage.expressions.LowerCaseExpression;
import com.yahoo.vespa.indexinglanguage.expressions.MultipartExpression;
import com.yahoo.vespa.indexinglanguage.expressions.ScriptExpression;
import com.yahoo.vespa.indexinglanguage.expressions.StatementExpression;
import com.yahoo.vespa.indexinglanguage.expressions.TypeContext;
import com.yahoo.vespa.indexinglanguage.expressions.VerificationException;
import com.yahoo.vespa.indexinglanguage.parser.IndexingInput;
import com.yahoo.yolean.Exceptions;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.yahoo.language.process.Embedder.Modality.IMAGE;
import static com.yahoo.language.process.Embedder.Modality.TEXT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests embedding of an image in a raw value, and of a text and an image as a multipart input:
 * 'input text, input image | embed'.
 *
 * @author glebashnik
 */
public class MultimodalEmbeddingScriptTestCase {

    private static final TensorType tensorType = TensorType.fromSpec("tensor(d[4])");
    /** The 3 byte signature of a JPEG file. */
    private static final byte[] image = new byte[] { (byte)0xFF, (byte)0xD8, (byte)0xFF };

    /** A tester with an embedder which accepts a text, an image, or both. */
    private final EmbeddingScriptTester tester = new EmbeddingScriptTester(Map.of("emb1", new InputEmbedder()));

    @Test
    public void testEmbedImage() {
        assertEmbedding("[0, 103, 0, 0]", "input myImage | embed | attribute 'myTensor'", null, image);
        assertEmbedding(null, "input myImage | embed | attribute 'myTensor'", null, null);
        var e = assertThrows(InvalidInputException.class,
                             () -> embed(tester, "input myImage | embed | attribute 'myTensor'", null, new byte[0]));
        assertEquals("Error executing 'input myImage | embed | attribute myTensor': " +
                     "Binary data to embed must be a JPEG, PNG or GIF image, but got 0 bytes",
                     Exceptions.toMessageString(e));
    }

    @Test
    public void testRawArrayIsNotAccepted() {
        var expression = tester.expressionFrom("input myImages | embed | attribute 'myTensor'");
        var adapter = new SimpleTestAdapter();
        adapter.createField(new Field("myImages", new ArrayDataType(DataType.RAW)));
        var tensorField = new Field("myTensor", new TensorDataType(TensorType.fromSpec("tensor(image{},d[4])")));
        adapter.createField(tensorField);
        expression.setStatementOutput(new DocumentType("myDocument"), tensorField);

        var e = assertThrows(VerificationException.class, () -> expression.resolve(new TypeContext(adapter)));
        assertEquals("Invalid expression 'embed': This requires either a string, raw or array<string> " +
                     "input type, or a string and a raw separated by a comma, but got Array<raw>",
                     Exceptions.toMessageString(e));
    }

    @Test
    public void testEmbedTextAndImage() {
        assertEmbedding("[5, 103, 0, 0]", "input myText, input myImage | embed | attribute 'myTensor'", "hello", image);
        // The order of the parts has no meaning
        assertEmbedding("[5, 103, 0, 0]", "input myImage, input myText | embed | attribute 'myTensor'", "hello", image);
    }

    @Test
    public void testPartsBindLooserThanConcatenationAndTighterThanPipe() {
        assertEmbedding("[11, 103, 0, 0]", "input myText . ' ' . input myText, input myImage | embed | attribute 'myTensor'", "hello", image);
        assertEmbedding("[2, 103, 0, 0]", "(input myText | substring 0 2), input myImage | embed | attribute 'myTensor'", "hello", image);
    }

    @Test
    public void testPartsMustBeOneStringAndOneRaw() {
        var e = assertThrows(VerificationException.class,
                             () -> embed(tester, "input myText, input myText | embed | attribute 'myTensor'", "hello", image));
        assertTrue(e.getMessage(), e.getMessage().contains("The parts to embed must be one string and one raw, " +
                                                           "but got 2 parts: [string, string]. " +
                                                           "Use '.' to join strings into one part"));

        e = assertThrows(VerificationException.class,
                         () -> embed(tester, "input myImage, input myImage | embed | attribute 'myTensor'", "hello", image));
        assertTrue(e.getMessage(), e.getMessage().contains("but got 2 parts: [raw, raw]"));
        assertFalse(e.getMessage(), e.getMessage().contains("to join strings"));

        e = assertThrows(VerificationException.class,
                         () -> embed(tester, "input myText, input myImage, input myText | embed | attribute 'myTensor'", "hello", image));
        assertTrue(e.getMessage(), e.getMessage().contains("but got 3 parts: [string, raw, string]"));

        e = assertThrows(VerificationException.class,
                         () -> embed(tester, "input myText, (input myText | to_int) | embed | attribute 'myTensor'", "1", image));
        assertTrue(e.getMessage(), e.getMessage().contains("Each part to embed must be a string or raw, but part 2 is int"));
    }

    @Test
    public void testMissingPartGivesNoEmbedding() {
        assertEmbedding(null, "input myText, input myImage | embed | attribute 'myTensor'", "hello", null);
        assertEmbedding(null, "input myText, input myImage | embed | attribute 'myTensor'", null, image);
        assertEmbedding(null, "input myText, input myImage | embed | attribute 'myTensor'", null, null);
    }

    @Test
    public void removeMe() {
        assertEmbedding(null, "input myText, input myImage | embed | attribute 'myTensor'", null, image);
    }

    @Test
    public void testBlankTextIsGivenToEmbedder() {
        // The embedder of this test returns the length of the text in the first cell
        assertEmbedding("[1, 103, 0, 0]", "input myText, input myImage | embed | attribute 'myTensor'", " ", image);
        assertEmbedding("[0, 103, 0, 0]", "input myText, input myImage | embed | attribute 'myTensor'", "", image);
    }

    @Test
    public void testEmptyImageIsRejected() {
        var e = assertThrows(InvalidInputException.class,
                             () -> embed(tester, "input myText, input myImage | embed | attribute 'myTensor'", "hello", new byte[0]));
        assertEquals("Binary data to embed must be a JPEG, PNG or GIF image, but got 0 bytes", e.getCause().getMessage());
    }

    @Test
    public void testEmptyStringInPlaceOfMissingTextGivesEmbedding() {
        String statement = "(input myText || \"\"), input myImage | embed | attribute 'myTensor'";
        assertEmbedding("[5, 103, 0, 0]", statement, "hello", image);
        assertEmbedding("[0, 103, 0, 0]", statement, null, image);

        // The update does not include the stored text, so the empty string stands in for it
        assertEquals(embedding("[0, 103, 0, 0]"), embedUpdate(statement, "myImage", new Raw(image)));
    }

    @Test
    public void testChoiceFallsBackToPartWhichDocumentHas() {
        String statement = "(input myText, input myImage | embed) || (input myText | embed) || (input myImage | embed) | " +
                           "attribute 'myTensor'";
        assertEmbedding("[5, 103, 0, 0]", statement, "hello", image);
        assertEmbedding("[5, 0, 0, 0]", statement, "hello", null);
        assertEmbedding("[0, 103, 0, 0]", statement, null, image);
        assertEmbedding(null, statement, null, null);
    }

    @Test
    public void testFallbackReplacesEmbeddingInPartialUpdateOfOnePart() {
        String statement = "(input myText, input myImage | embed) || (input myText | embed) | attribute myTensor";
        // The update does not include the stored image, so the fallback embeds the text alone
        assertEquals(embedding("[5, 0, 0, 0]"), embedUpdate(statement, "myText", new StringFieldValue("hello")));
    }

    @Test
    public void testClearedImageGivesNoEmbedding() {
        assertEquals(Optional.empty(),
                     embedUpdate("input myImage | embed | attribute 'myTensor'", "myImage", FieldUpdate::createClearField));
        assertEquals(Optional.empty(),
                     embedUpdate("(input myText || \"\"), input myImage | embed | attribute 'myTensor'", "myImage",
                                 FieldUpdate::createClearField));
    }

    /** Executes the statement on a partial update which assigns one field, and returns the embedding it writes, if any. */
    private Optional<Tensor> embedUpdate(String statement, String fieldName, FieldValue value) {
        return embedUpdate(statement, fieldName, field -> FieldUpdate.createAssign(field, value));
    }

    /** Executes the statement on a partial update of one field, and returns the embedding it writes, if any. */
    private Optional<Tensor> embedUpdate(String statement, String fieldName, Function<Field, FieldUpdate> fieldUpdate) {
        var documentType = new DocumentType("myDocument");
        documentType.addField(new Field("myText", DataType.STRING));
        documentType.addField(new Field("myImage", DataType.RAW));
        var tensorField = new Field("myTensor", new TensorDataType(tensorType));
        documentType.addField(tensorField);
        var script = tester.expressionFrom(statement);
        script.setStatementOutput(documentType, tensorField);
        script.resolve(documentType);
        var update = new DocumentUpdate(documentType, "id:ns:myDocument::1");
        update.addFieldUpdate(fieldUpdate.apply(documentType.getField(fieldName)));
        var output = Expression.execute(script, update);
        if (output == null || output.getFieldUpdate("myTensor") == null) return Optional.empty();
        return ((TensorFieldValue)output.getFieldUpdate("myTensor").getValueUpdate(0).getValue()).getTensor();
    }

    @Test
    public void testPartWhichRequiresInputMakesMultipartRequireInput() {
        assertFalse(new MultipartExpression(List.of(new InputExpression("myText"), new InputExpression("myImage"))).requiresInput());
        assertTrue(new MultipartExpression(List.of(new LowerCaseExpression(), new InputExpression("myImage"))).requiresInput());

        assertEmbedding("[5, 103, 0, 0]", "input myText | lowercase, input myImage | embed | attribute 'myTensor'", "HELLO", image);
    }

    @Test
    public void testBinaryDataWhichIsNotImageIsRejected() {
        var e = assertThrows(InvalidInputException.class,
                             () -> embed(tester, "input myImage | embed | attribute 'myTensor'", null, new byte[] { 1, 2, 3 }));
        assertEquals("Binary data to embed must be a JPEG, PNG or GIF image", e.getCause().getMessage());
    }

    @Test
    public void testLanguageIsDetectedFromTextOnly() throws Exception {
        var detectedTexts = new ArrayList<String>();
        var linguistics = new SimpleLinguistics() {
            @Override
            public Detector getDetector() {
                Detector detector = super.getDetector();
                return new Detector() {
                    @Override
                    public Detection detect(byte[] input, int offset, int length, Hint hint) { return detector.detect(input, offset, length, hint); }
                    @Override
                    public Detection detect(ByteBuffer input, Hint hint) { return detector.detect(input, hint); }
                    @Override
                    public Detection detect(String input, Hint hint) {
                        detectedTexts.add(input);
                        return detector.detect(input, hint);
                    }
                };
            }
        };
        var context = new ScriptParserContext(linguistics, Map.of(), Map.of("emb1", new InputEmbedder()), Map.of())
                .setInputStream(new IndexingInput("input myText, input myImage | embed | attribute 'myTensor'"));

        assertEquals(embedding("[5, 103, 0, 0]"), embed(Expression.newInstance(context), tensorType.toString(), "hello", image));
        assertEquals(List.of("hello"), detectedTexts);
    }

    @Test
    public void testImageDoesNotDecideLanguage() {
        var languages = new ArrayList<Language>();
        var embedder = new InputEmbedder() {
            @Override
            public Tensor embed(Input input, Context context, TensorType tensorType) {
                languages.add(context.getLanguage());
                return super.embed(input, context, tensorType);
            }
        };
        var documentType = new DocumentType("myDocument");
        documentType.addField(new Field("myText", DataType.STRING));
        documentType.addField(new Field("myImage", DataType.RAW));
        var tensorField = new Field("myTensor", new TensorDataType(tensorType));
        documentType.addField(tensorField);
        documentType.addField(new Field("myTextTensor", new TensorDataType(tensorType)));
        var script = new EmbeddingScriptTester(Map.of("emb1", embedder))
                .expressionFrom("{ input myImage | embed | attribute myTensor; input myText | embed | attribute myTextTensor; }");
        script.setStatementOutput(documentType, tensorField);
        script.resolve(documentType);

        var document = new Document(documentType, "id:ns:myDocument::1");
        document.setFieldValue("myImage", new Raw(image));
        document.setFieldValue("myText", new StringFieldValue("こんにちは"));
        Expression.execute(script, document);

        // The image has no language, and the text after the image gets the language detected from that text
        assertEquals(List.of(Language.UNKNOWN, Language.JAPANESE), languages);

        // A blank text with an image has no language either
        languages.clear();
        var multipart = new EmbeddingScriptTester(Map.of("emb1", embedder))
                .expressionFrom("{ input myText, input myImage | embed | attribute myTensor; }");
        multipart.setStatementOutput(documentType, tensorField);
        multipart.resolve(documentType);
        document.setFieldValue("myText", new StringFieldValue(" "));
        Expression.execute(multipart, document);
        assertEquals(List.of(Language.UNKNOWN), languages);
    }

    @Test
    public void testOnlyTextAloneIsBatched() {
        var embedder = new BatchingInputEmbedder();
        var batching = new EmbeddingScriptTester(Map.of("emb1", embedder));

        assertEquals(embedding("[5, 103, 0, 0]"),
                     embed(batching, "input myText, input myImage | embed | attribute 'myTensor'", "hello", image));
        assertEquals(1, embedder.inputWithImageCount);
        assertEquals(0, embedder.textBatchCount);

        assertEquals(embedding("[0, 103, 0, 0]"),
                     embed(batching, "input myImage | embed | attribute 'myTensor'", null, image));
        assertEquals(2, embedder.inputWithImageCount);
        assertEquals(0, embedder.textBatchCount);

        assertEquals(embedding("[5, 0, 0, 0]"),
                     embed(batching, "input myText | embed | attribute 'myTensor'", "hello", null));
        assertEquals(2, embedder.inputWithImageCount);
        assertEquals(1, embedder.textBatchCount);
    }

    @Test
    public void testPartialUpdateOnlyEmbedsWhenItHasAllParts() {
        var documentType = new DocumentType("myDocument");
        documentType.addField(new Field("myText", DataType.STRING));
        documentType.addField(new Field("myImage", DataType.RAW));
        var tensorField = new Field("myTensor", new TensorDataType(tensorType));
        documentType.addField(tensorField);
        var script = tester.expressionFrom("{ input myText | attribute myText; " +
                                           "input myText, input myImage | embed | attribute myTensor; }");
        script.setStatementOutput(documentType, tensorField);
        script.resolve(documentType);

        // An update of one part writes no embedding, since the stored document may have the other part
        var textUpdate = new DocumentUpdate(documentType, "id:ns:myDocument::1");
        textUpdate.addFieldUpdate(FieldUpdate.createAssign(documentType.getField("myText"), new StringFieldValue("hello")));
        assertEquals(Set.of("myText"), updatedFieldsOf(Expression.execute(script, textUpdate)));

        var imageUpdate = new DocumentUpdate(documentType, "id:ns:myDocument::1");
        imageUpdate.addFieldUpdate(FieldUpdate.createAssign(documentType.getField("myImage"), new Raw(image)));
        assertEquals(Set.of(), updatedFieldsOf(Expression.execute(script, imageUpdate)));

        var fullUpdate = new DocumentUpdate(documentType, "id:ns:myDocument::1");
        fullUpdate.addFieldUpdate(FieldUpdate.createAssign(documentType.getField("myText"), new StringFieldValue("hello")));
        fullUpdate.addFieldUpdate(FieldUpdate.createAssign(documentType.getField("myImage"), new Raw(image)));
        var output = Expression.execute(script, fullUpdate);
        assertEquals(Set.of("myText", "myTensor"), updatedFieldsOf(output));
        assertEquals(Tensor.from(tensorType, "[5, 103, 0, 0]"),
                     ((TensorFieldValue)output.getFieldUpdate("myTensor").getValueUpdate(0).getValue()).getTensor().get());
    }

    private static Set<String> updatedFieldsOf(DocumentUpdate update) {
        if (update == null) return Set.of();
        return update.fieldUpdates().stream().map(fieldUpdate -> fieldUpdate.getField().getName()).collect(Collectors.toSet());
    }

    @Test
    public void testTextEmbedderRejectsImage() {
        var textOnly = new EmbeddingScriptTester(Map.of("emb1", new EmbeddingScriptTester.MockIndexedEmbedder("myDocument.myTensor")));
        var e = assertThrows(IllegalArgumentException.class,
                             () -> embed(textOnly, "input myImage | embed emb1 | attribute 'myTensor'", null, image));
        assertEquals("Embedder 'emb1' accepts text, but is given image", e.getCause().getMessage());

        e = assertThrows(IllegalArgumentException.class,
                         () -> embed(textOnly, "input myImage | embed | attribute 'myTensor'", null, image));
        assertEquals("The embedder accepts text, but is given image", e.getCause().getMessage());

        e = assertThrows(IllegalArgumentException.class,
                         () -> embed(textOnly, "input myText, input myImage | embed emb1 | attribute 'myTensor'", "hello", image));
        assertEquals("Embedder 'emb1' accepts text, but is given text and image", e.getCause().getMessage());

        // A part whose type is only known when the document is fed is checked for each document
        var fed = assertThrows(InvalidInputException.class,
                               () -> embed(textOnly, "input myText, (input myImage || _) | embed emb1 | attribute 'myTensor'", "hello", image));
        assertEquals("Embedder 'emb1' accepts text, but is given text and image", fed.getCause().getMessage());

        // The rejection names the parts of the statement, also for a document with an empty image
        e = assertThrows(IllegalArgumentException.class,
                         () -> embed(textOnly, "input myText, input myImage | embed emb1 | attribute 'myTensor'", "hello", new byte[0]));
        assertEquals("Embedder 'emb1' accepts text, but is given text and image", e.getCause().getMessage());
    }

    @Test
    public void testEmbedderWhichOnlyAcceptsImage() {
        var imageOnly = new EmbeddingScriptTester(Map.of("emb1", new InputEmbedder(Set.of(Set.of(IMAGE)))));
        assertEquals(embedding("[0, 103, 0, 0]"), embed(imageOnly, "input myImage | embed emb1 | attribute 'myTensor'", null, image));

        var e = assertThrows(IllegalArgumentException.class,
                             () -> embed(imageOnly, "input myText | embed emb1 | attribute 'myTensor'", "hello", null));
        assertEquals("Embedder 'emb1' accepts image, but is given text", e.getCause().getMessage());
    }

    @Test
    public void testEmbedderWhichAcceptsTextOrImageButNotBoth() {
        var textOrImage = new EmbeddingScriptTester(Map.of("emb1",
                                                           new InputEmbedder(Set.of(Set.of(TEXT), Set.of(IMAGE)))));
        assertEquals(embedding("[5, 0, 0, 0]"), embed(textOrImage, "input myText | embed emb1 | attribute 'myTensor'", "hello", null));
        assertEquals(embedding("[0, 103, 0, 0]"), embed(textOrImage, "input myImage | embed emb1 | attribute 'myTensor'", null, image));

        var e = assertThrows(IllegalArgumentException.class,
                             () -> embed(textOrImage, "input myText, input myImage | embed emb1 | attribute 'myTensor'", "hello", image));
        assertEquals("Embedder 'emb1' accepts image or text, but is given text and image", e.getCause().getMessage());
    }

    @Test
    public void testEmbedderWhichOnlyAcceptsTextWithImage() {
        var textWithImage = new EmbeddingScriptTester(Map.of("emb1", new InputEmbedder(Set.of(Set.of(TEXT, IMAGE)))));
        String statement = "input myText, input myImage | embed emb1 | attribute 'myTensor'";
        assertEquals(embedding("[5, 103, 0, 0]"), embed(textWithImage, statement, "hello", image));

        // An empty text is a text
        assertEquals(embedding("[0, 103, 0, 0]"), embed(textWithImage, statement, "", image));

        assertEquals(Optional.empty(), embed(textWithImage, statement, "hello", null));
    }

    @Test
    public void testExpressionWhichDoesNotAcceptMultipartInputIsRejected() {
        var e = assertThrows(VerificationException.class,
                             () -> embed(tester, "input myText, input myImage | lowercase | embed | attribute 'myTensor'", "hello", image));
        assertEquals("Invalid expression 'lowercase': Expected string input, got Array<any>", e.getMessage());

        e = assertThrows(VerificationException.class,
                         () -> embed(tester, "input myText, input myImage | attribute 'myTensor'", "hello", image));
        assertEquals("Invalid expression 'attribute myTensor': Expected tensor(d[4]) input, got Array<any>", e.getMessage());
    }

    @Test
    public void testEmbedWithoutOutputTypeFailsWithMessage() {
        var e = assertThrows(IllegalStateException.class,
                             () -> embed(tester, "input myText | embed", "hello", image));
        assertEquals("The output type of embed is unresolved", e.getMessage());
    }

    @Test
    public void testMultipartInputWhichNothingConsumesIsRejected() {
        String message = "A multipart input must be followed by an expression which consumes it, such as embed";
        String type = tensorType.toString();
        // A comma in place of a pipe
        var e = assertThrows(VerificationException.class,
                             () -> embed(script("input myText | embed | attribute 'myTensor', summary 'myTensor'"), type, "hello", image));
        assertEquals("Invalid expression 'attribute myTensor, summary myTensor': " + message, e.getMessage());

        e = assertThrows(VerificationException.class,
                         () -> embed(script("input myText | (input myText, input myImage)"), type, "hello", image));
        assertEquals("Invalid expression 'input myText, input myImage': " + message, e.getMessage());

        e = assertThrows(VerificationException.class,
                         () -> embed(script("(input myText, input myImage) || input myText"), type, "hello", image));
        assertEquals("Invalid expression 'input myText, input myImage': " + message, e.getMessage());

        assertEquals(embedding("[5, 103, 0, 0]"),
                     embed(script("(input myText, input myImage) | embed | attribute 'myTensor'"), type, "hello", image));

        // A for_each passes on the value of its body for each element
        e = assertThrows(VerificationException.class,
                         () -> embed(script("input myText | to_array | for_each { _, input myImage }"), type, "hello", image));
        assertEquals("Invalid expression '_, input myImage': " + message, e.getMessage());

        // A switch and a select_input discard the value of a case
        e = assertThrows(VerificationException.class,
                         () -> embed(script("input myText | switch { case \"hello\": input myText, input myImage; default: input myText; } | " +
                                            "embed | attribute 'myTensor'"), type, "hello", image));
        assertEquals("Invalid expression 'input myText, input myImage': " + message +
                     ", inside the case, since switch discards the value of a case", e.getMessage());
        e = assertThrows(VerificationException.class,
                         () -> embed(script("input myText | switch { case \"x\": input myText; default: input myText, input myImage; }"), type, "hello", image));
        assertEquals("Invalid expression 'input myText, input myImage': " + message +
                     ", inside the case, since switch discards the value of a case", e.getMessage());
        e = assertThrows(VerificationException.class,
                         () -> embed(script("select_input { myText: input myText, input myImage; } | embed | attribute 'myTensor'"),
                                     type, "hello", image));
        assertEquals("Invalid expression 'input myText, input myImage': " + message +
                     ", inside the case, since select_input discards the value of a case", e.getMessage());

        assertEquals(embedding("[5, 103, 0, 0]"),
                     embed(script("input myText | switch { case \"hello\": input myText, input myImage | embed | attribute 'myTensor'; " +
                                   "default: input myText; }"),
                           type, "hello", image));
        assertEquals(embedding("[5, 103, 0, 0]"),
                     embed(script("select_input { myText: input myText, input myImage | embed | attribute 'myTensor'; }"),
                           type, "hello", image));
    }

    /** Returns a script with the given statement, as the config model gives the statements of a field. */
    private ScriptExpression script(String statement) {
        Expression expression = tester.expressionFrom(statement);
        return new ScriptExpression(expression instanceof StatementExpression s ? s : new StatementExpression(expression));
    }

    @Test
    public void testMultipartInputInParenthesesAndBeforeChoice() {
        assertEmbedding("[5, 103, 0, 0]", "(input myText, input myImage) | embed | attribute 'myTensor'", "hello", image);
        assertEmbedding("[5, 103, 0, 0]", "input myText, input myImage | embed || embed | attribute 'myTensor'", "hello", image);
    }

    @Test
    public void testPartsRequireSingleEmbeddingTarget() {
        var e = assertThrows(VerificationException.class,
                             () -> embed(tester, "input myText, input myImage | embed emb1 chunk | attribute 'myTensor'",
                                         "tensor(chunk{},token{},d[4])", "hello", image));
        assertTrue(e.getMessage(),
                   e.getMessage().contains("Input is a string and a raw, so output must be a rank 1 tensor"));
    }

    @Test
    public void testToString() {
        assertEquals("input myText . \" \" . input myText, input myImage | embed emb1 | attribute myTensor",
                     tester.expressionFrom("input myText . ' ' . input myText, input myImage | embed emb1 | attribute myTensor").toString());
        assertEquals("(input myText | lowercase), input myImage | embed emb1 | attribute myTensor",
                     tester.expressionFrom("(input myText | lowercase), input myImage | embed emb1 | attribute myTensor").toString());
    }

    private static Optional<Tensor> embedding(String tensor) {
        return Optional.of(Tensor.from(tensorType, tensor));
    }

    private void assertEmbedding(String expected, String statement, String text, byte[] image) {
        assertEquals(Optional.ofNullable(expected).map(e -> Tensor.from(tensorType, e)),
                     embed(tester, statement, text, image));
    }

    private static Optional<Tensor> embed(EmbeddingScriptTester tester, String statement, String text, byte[] image) {
        return embed(tester, statement, tensorType.toString(), text, image);
    }

    private static Optional<Tensor> embed(EmbeddingScriptTester tester, String statement, String targetType,
                                          String text, byte[] image) {
        return embed(tester.expressionFrom(statement), targetType, text, image);
    }

    /** Embeds a complete document, as a put does, and returns the embedding written to the document, if any. */
    private static Optional<Tensor> embed(Expression expression, String targetType, String text, byte[] image) {
        var documentType = new DocumentType("myDocument");
        documentType.addField(new Field("myText", DataType.STRING));
        documentType.addField(new Field("myImage", DataType.RAW));
        var tensorField = new Field("myTensor", new TensorDataType(TensorType.fromSpec(targetType)));
        documentType.addField(tensorField);
        var document = new Document(documentType, "id:ns:myDocument::1");
        if (text != null)
            document.setFieldValue("myText", new StringFieldValue(text));
        if (image != null)
            document.setFieldValue("myImage", new Raw(image));
        expression.setStatementOutput(documentType, tensorField);
        var output = Expression.execute(expression, document);
        return Optional.ofNullable((TensorFieldValue)output.getFieldValue("myTensor")).flatMap(TensorFieldValue::getTensor);
    }

    /** An embedder with dynamic batching, which counts its batches of texts and its inputs with an image. */
    private static class BatchingInputEmbedder extends InputEmbedder {

        int textBatchCount = 0;
        int inputWithImageCount = 0;

        @Override
        public Batching batchingConfig() { return Batching.of(8, Duration.ofMillis(100)); }

        @Override
        public List<Tensor> embed(List<String> texts, Context context, TensorType tensorType) {
            textBatchCount++;
            return super.embed(texts, context, tensorType);
        }

        @Override
        public Tensor embed(Input input, Context context, TensorType tensorType) {
            if (input.image().isPresent()) inputWithImageCount++;
            return super.embed(input, context, tensorType);
        }

    }

    /**
     * An embedder which returns the length of the text in the first cell,
     * and 100 plus the number of bytes of the image in the second cell.
     * A part which the input does not have gives 0.
     */
    private static class InputEmbedder implements Embedder {

        private final Set<Set<Modality>> supportedModalities;

        InputEmbedder() { this(Set.of(Set.of(TEXT), Set.of(IMAGE), Set.of(TEXT, IMAGE))); }

        InputEmbedder(Set<Set<Modality>> supportedModalities) {
            this.supportedModalities = supportedModalities;
        }

        @Override
        public Set<Set<Modality>> supportedModalities() { return supportedModalities; }

        @Override
        public List<Integer> embed(String text, Context context) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Tensor embed(String text, Context context, TensorType tensorType) {
            return embed(Input.of(text), context, tensorType);
        }

        @Override
        public Tensor embed(Input input, Context context, TensorType tensorType) {
            assertEquals("myDocument.myTensor", context.getDestination());
            int text = input.text().map(String::length).orElse(0);
            int image = input.image().map(i -> 100 + i.data().remaining()).orElse(0);
            return Tensor.from(tensorType, "[" + text + ", " + image + ", 0, 0]");
        }

    }

}
