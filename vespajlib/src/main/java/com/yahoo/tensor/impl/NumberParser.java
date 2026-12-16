// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.tensor.impl;

import ch.randelshofer.fastdoubleparser.JavaDoubleParser;
import ch.randelshofer.fastdoubleparser.JavaFloatParser;

/**
 * Parses numbers as Double.parseDouble and Float.parseFloat do, but faster.
 *
 * @author andreer
 */
public class NumberParser {

    private NumberParser() {}

    /** Parses the number in string from start to end as Double.parseDouble does */
    public static double parseDouble(String string, int start, int end) {
        // FastDoubleParser ignores exponent digits beyond 1024, which changes the value of hex numbers and of
        // numbers of hundreds of digits, and it rounds some hex numbers of 16 digits wrongly: parse those with the JDK
        if (end - start <= 100 && ! isHex(string, start, end)) {
            double value = JavaDoubleParser.parseDouble(string, start, end - start);
            // FastDoubleParser returns NaN or Infinity for some invalid numbers, such as e5NaN: parse those with the JDK
            if (Double.isFinite(value)) return value;
        }
        return Double.parseDouble(string.substring(start, end));
    }

    /** Parses the string as Double.parseDouble does */
    public static double parseDouble(String string) {
        return parseDouble(string, 0, string.length());
    }

    /** Parses the number in string from start to end as Float.parseFloat does */
    public static float parseFloat(String string, int start, int end) {
        // As for doubles, except that hex numbers of less than 20 chars are parsed right, as an exponent
        // beyond 1024 makes a float overflow or underflow anyway
        if (end - start < 20 || end - start <= 100 && ! isHex(string, start, end)) {
            float value = JavaFloatParser.parseFloat(string, start, end - start);
            // FastDoubleParser returns NaN or Infinity for some invalid numbers, such as e5NaN: parse those with the JDK
            if (Float.isFinite(value)) return value;
        }
        return Float.parseFloat(string.substring(start, end));
    }

    private static boolean isHex(String string, int start, int end) {
        if (start >= end) return false;
        int xPosition = start + (string.charAt(start) == '-' || string.charAt(start) == '+' ? 2 : 1);
        return xPosition < end && (string.charAt(xPosition) | 0x20) == 'x';
    }

}
