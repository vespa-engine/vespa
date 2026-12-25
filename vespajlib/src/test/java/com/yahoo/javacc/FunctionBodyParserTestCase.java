// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.javacc;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/**
 * @author bratseth
 */
public class FunctionBodyParserTestCase {

    @Test
    public void testUnprefixedBody() throws IOException {
        assertBody("a + b", " a + b } rest");
        assertBody("a +\n    b", "\n    a +\n    b\n  } rest");
    }

    @Test
    public void testLegacyPrefixedBody() throws IOException {
        assertBody("a + b", " expression: a + b } rest");
        assertBody("a + b", "\n  expression {\n    a + b\n  }\n} rest");
        assertBody("a + b", "\n  # A comment\n  expression: a + b\n} rest");
    }

    @Test
    public void testBracesInsideBody() throws IOException {
        assertBody("tensor(x{}):{{x:a}:1} + \"}\"", " tensor(x{}):{{x:a}:1} + \"}\" } rest");
        assertBody("# a } comment\n  a", "\n  # a } comment\n  a\n} rest");
    }

    @Test
    public void testUnterminatedBody() {
        assertThrows(IOException.class, () -> FunctionBodyParser.parse(new FastCharStream(" a + b")));
    }

    private static void assertBody(String expectedBody, String input) throws IOException {
        FastCharStream stream = new FastCharStream(input);
        assertEquals(expectedBody, FunctionBodyParser.parse(stream));
        StringBuilder rest = new StringBuilder();
        try {
            while (true) rest.append(stream.readChar());
        }
        catch (IOException e) { // end of input
        }
        assertEquals(" rest", rest.toString());
    }

}
