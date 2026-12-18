// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.document.select.parser;

import com.yahoo.javacc.UnicodeUtilities;

import java.math.BigInteger;

/**
 * @author Simon Thoresen Hult
 */
public class SelectParserUtils {

    static long decodeLong(String str) {
        if (str.startsWith("0x") || str.startsWith("0X")) {
            str = Long.toString(new BigInteger(str.substring(2), 16).longValue());
        }
        return Long.decode(str);
    }

    /**
     * Quotes a string so that it can be parsed by both the Java and the C++ document selection parsers.
     * Only quote, backslash, tab, newline, form feed and carriage return are escaped; all other characters,
     * including non-ASCII ones, are kept as-is, since the C++ parser does not support \\u escapes.
     */
    public static String quote(String str, char quote) {
        StringBuilder b = new StringBuilder(str.length() + 2);
        b.append(quote);
        for (int i = 0; i < str.length(); ++i) {
            char c = str.charAt(i);
            switch (c) {
                case '\\' -> b.append("\\\\");
                case '\t' -> b.append("\\t");
                case '\n' -> b.append("\\n");
                case '\f' -> b.append("\\f");
                case '\r' -> b.append("\\r");
                default -> {
                    if (c == quote) b.append('\\');
                    b.append(c);
                }
            }
        }
        b.append(quote);
        return b.toString();
    }

    public static String unquote(String str) {
        return UnicodeUtilities.unquote(str);
    }
}
