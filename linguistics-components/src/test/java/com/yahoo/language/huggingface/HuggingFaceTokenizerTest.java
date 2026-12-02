// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

package com.yahoo.language.huggingface;

import com.yahoo.language.Language;
import com.yahoo.language.process.Embedder;
import com.yahoo.language.process.LinguisticsParameters;
import com.yahoo.language.process.StemMode;
import com.yahoo.language.tools.EmbedderTester;
import com.yahoo.text.Text;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;


/**
 * @author bjorncs
 */
class HuggingFaceTokenizerTest {

    @TempDir Path tmp;

    @Test
    void bert_tokenizer() throws IOException {
        try (var tokenizer = new HuggingFaceTokenizer.Builder()
                .addSpecialTokens(false)
                .addDefaultModel(decompressModelFile(tmp, "bert-base-uncased"))
                .build()) {
            var tester = new EmbedderTester(tokenizer);
            tester.assertSegmented("what was the impact of the manhattan project",
                                   "what", "was", "the", "impact", "of", "the", "manhattan", "project");
            tester.assertSegmented("overcommunication", "over", "##com", "##mun", "##ication");
            tester.assertEmbedded("what was the impact of the manhattan project",
                                  "tensor(x[8])",
                                  2054, 2001, 1996, 4254, 1997, 1996, 7128, 2622);
            tester.assertDecoded("what was the impact of the manhattan project");
        }
    }

    @Test
    void tokenizes_using_paraphrase_multilingual_mpnet_base_v2() throws IOException {
        try (var tokenizer = new HuggingFaceTokenizer.Builder()
                .addSpecialTokens(false)
                .addDefaultModel(decompressModelFile(tmp, "paraphrase-multilingual-mpnet-base-v2"))
                .build()) {
            var tester = new EmbedderTester(tokenizer);
            tester.assertSegmented("h", "▁h");
            tester.assertSegmented("he", "▁he");
            tester.assertSegmented("hel", "▁hel");
            tester.assertSegmented("hello", "▁hell", "o");
            tester.assertSegmented("hei", "▁hei");
            tester.assertSegmented("hei you", "▁hei", "▁you");
            tester.assertSegmented("hei  you", "▁hei", "▁you");
            tester.assertSegmented("this is another sentence", "▁this", "▁is", "▁another", "▁sentence");
            tester.assertSegmented("hello world!", "▁hell", "o", "▁world", "!");
            tester.assertSegmented("Hello, world!", "▁Hello", ",", "▁world", "!");
            tester.assertSegmented("HELLO, world!", "▁H", "ELLO", ",", "▁world", "!");
            tester.assertSegmented("KHJKJHHKJHHSH", "▁KH", "JK", "J", "H", "HK", "J", "HH", "SH");
            tester.assertSegmented("KHJKJHHKJHHSH hello", "▁KH", "JK", "J", "H", "HK", "J", "HH", "SH", "▁hell", "o");
            tester.assertSegmented("  hello  ", "▁hell", "o");
            tester.assertSegmented(")(/&#()/\"\")", "▁", ")(", "/", "&#", "(", ")", "/", "\"", "\")");
            tester.assertSegmented(")(/&#(small)/\"in quotes\")", "▁", ")(", "/", "&#", "(", "s", "mall", ")", "/", "\"", "in", "▁quote", "s", "\")");
            tester.assertSegmented("x.400AS", "▁x", ".", "400", "AS");
            tester.assertSegmented("A normal sentence. Yes one more.", "▁A", "▁normal", "▁sentence", ".", "▁Yes", "▁one", "▁more", ".");

            tester.assertEmbedded("hello, world!", "tensor(d[10])", 33600, 31, 4, 8999, 38);
            tester.assertEmbedded("Hello, world!", "tensor(d[10])", 35378, 4, 8999, 38);
            tester.assertEmbedded("hello, world!", "tensor(d[2])", 33600, 31, 4, 8999, 38);

            tester.assertDecoded("this is a sentence");
            tester.assertDecoded("hello, world!");
            tester.assertDecoded(")(/&#(small)/ \"in quotes\")");
        }
    }

    @Test
    void truncates_to_max_length() throws IOException {
        int maxLength = 3;
        var builder = new HuggingFaceTokenizer.Builder()
                .addDefaultModel(decompressModelFile(tmp, "bert-base-uncased"))
                .setMaxLength(maxLength)
                .setTruncation(true);
        String input = "what was the impact of the manhattan project";
        try (var tokenizerWithoutSpecialTokens = builder.addSpecialTokens(false).build();
             var tokenizerWithSpecialTokens = builder.addSpecialTokens(true).build()) {
            var encodingWithoutSpecialTokens = tokenizerWithoutSpecialTokens.encode(input);
            assertMaxLengthRespected(maxLength, encodingWithoutSpecialTokens);
            assertNotEquals(101, encodingWithoutSpecialTokens.ids().get(0));
            var encodingWithSpecialTokens = tokenizerWithSpecialTokens.encode(input);
            assertMaxLengthRespected(maxLength, encodingWithSpecialTokens);
            assertEquals(101, encodingWithSpecialTokens.ids().get(0));
        }
    }

    @Test
    void pads_to_max_length() throws IOException {
        var builder = new HuggingFaceTokenizer.Builder()
                .setTruncation(true)
                .addDefaultModel(decompressModelFile(tmp, "bert-base-uncased"))
                .addSpecialTokens(true).setMaxLength(32);
        String input = "what was the impact of the manhattan project";
        try (var tokenizerWithDefaultPadding = builder.build();
            var tokenizerWithPaddingDisabled = builder.setPadding(false).build();
            var tokenizerWithPaddingEnabled = builder.setPadding(true).build()) {
            assertMaxLengthRespected(10, tokenizerWithDefaultPadding.encode(input));
            assertMaxLengthRespected(10, tokenizerWithPaddingDisabled.encode(input));
            assertMaxLengthRespected(32, tokenizerWithPaddingEnabled.encode(input));
        }
    }

    @Test
    void provides_model_info() throws IOException {
        var expected = new ModelInfo(ModelInfo.TruncationStrategy.LONGEST_FIRST, ModelInfo.PaddingStrategy.LONGEST, 128, 0, 0);
        var actual = HuggingFaceTokenizer.getModelInfo(decompressModelFile(tmp, "paraphrase-multilingual-mpnet-base-v2"));
        assertEquals(expected, actual);
    }

    @Test
    void all_ways_of_tokenizing_give_the_same_tokens() throws IOException {
        for (String model : List.of("bert-base-uncased", "paraphrase-multilingual-mpnet-base-v2")) {
            for (boolean specialTokens : List.of(true, false)) {
                for (boolean padding : List.of(true, false)) {
                    for (int maxLength : List.of(0, 3, 16, 512)) { // 0: no truncation
                        var builder = new HuggingFaceTokenizer.Builder()
                                .addDefaultModel(decompressModelFile(tmp, model))
                                .addSpecialTokens(specialTokens)
                                .setTruncation(maxLength > 0)
                                .setPadding(padding && maxLength > 0);
                        if (maxLength > 0) builder.setMaxLength(maxLength);
                        try (var tokenizer = builder.build()) {
                            for (int length : List.of(0, 10, 1000, 5000))
                                assertAllGiveTheSameTokens(messyText(length), tokenizer);
                        }
                    }
                }
            }
        }
    }

    private static void assertAllGiveTheSameTokens(String text, HuggingFaceTokenizer tokenizer) {
        Encoding encoding = tokenizer.encode(text);
        Encoding withoutOverflow = new Encoding(
                encoding.ids(), encoding.typeIds(), encoding.tokens(), encoding.wordIds(),
                encoding.attentionMask(), encoding.specialTokenMask(), encoding.charTokenSpans(), List.of());
        assertEquals(withoutOverflow, tokenizer.encodeWithoutOverflow(text, Language.UNKNOWN));

        List<Integer> ids = encoding.ids().stream().map(Math::toIntExact).toList();
        assertEquals(ids, tokenizer.embed(text, new Embedder.Context("test")));

        var parameters = new LinguisticsParameters(Language.UNKNOWN, StemMode.NONE, false, false);
        assertEquals(encoding.tokens(), tokenizer.segment(text, parameters));
    }

    /** Returns text with all kinds of whitespace, accents, casing and specially treated tokens. */
    private static String messyText(int length) {
        List<String> words = List.of(
                "what", "was", "the", "impact", "of", "Manhattan", "project", "overcommunication",
                "don't", "3.14", "x.400AS", "KHJKJHHKJHHSH", ")(/&#()/\"\")",
                "a", "I", ",", ".", "!", "-",
                "[MASK]", "<mask>", "[SEP]", "</s>",
                "\u00e9t\u00e9",                         // precomposed accents
                "e\u0301te\u0301",                       // combining accents
                "\u0301", "\u200b", "\u00ad",            // lone accent, zero width space, soft hyphen
                "\u0130stanbul",                         // lowercases to two characters
                "\u039f\u0394\u039f\u03a3",              // lowercases differently at the end of a word
                "\u043f\u0440\u0438\u0432\u0435\u0442",  // Cyrillic
                "\u4e2d\u6587\u5b57",                    // Chinese
                "\ufb01n", "\uff21\uff22",               // ligature, fullwidth letters
                "\ud83d\ude00");                         // outside the basic multilingual plane
        List<String> separators = List.of(
                " ", " ", " ", " ", " ", "  ", "   ", "",
                "\n", " \n", "\n ", "\r\n", "\t",
                "\u00a0", " \u00a0", "\u00a0 ", "\u3000"); // no-break and ideographic space
        var random = new Random(length);
        var text = new StringBuilder();
        while (text.length() < length) {
            text.append(words.get(random.nextInt(words.size())));
            text.append(separators.get(random.nextInt(separators.size())));
        }
        return text.toString();
    }

    private static void assertMaxLengthRespected(int maxLength, Encoding encoding) {
        assertEquals(maxLength, encoding.ids().size());
        assertEquals(maxLength, encoding.tokens().size());
        assertEquals(maxLength, encoding.attentionMask().size());
        assertEquals(maxLength, encoding.typeIds().size());
    }

    private static Path decompressModelFile(Path tmp, String model) throws IOException {
        var source = Paths.get(Text.format("src/test/models/huggingface/%s.json.gz", model));
        Path destination = tmp.resolve(source.getFileName().toString().replace(".gz", ""));
        try (InputStream in = new GZIPInputStream(Files.newInputStream(source));
             OutputStream out = Files.newOutputStream(destination, StandardOpenOption.CREATE)) {
            in.transferTo(out);
        }
        return destination;
    }

}
