// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.tensor.impl;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/**
 * @author andreer
 */
public class NumberParserTestCase {

    @Test
    public void testParsesAsFloatAndDoubleParse() {
        String[] numbers = {
                "0", "-0", "0.0", "-0.0", "00", "0e0", "0e9999", "-0e-9999", "1.", ".5", "-.5", "1.e5", "1E-05", "1e0005",
                "0.031121889301695318", "3.4028235e38", "3.4028236e38", "3.4028235677973366e38", "1e39", "1.4e-45", "7e-46",
                "9007199254740993", "9999999999999999999", "12345678901234567890", "1234567890123456789e-30",
                "16777217", "1.00000005960464477539062", "1.000000059604644775390625", "1.0000001788139343",
                "", " ", " 1", "1 ", "-", "+", ".", "e5", "1e", "1e+", "--1", "1-", "1..2", "1e5.5", "+1", "1f", "1D",
                "0x1p3", "0X1.8P1", "Infinity", "-Infinity", "NaN", "inf", "1_0", "\u0661", "e5NaN", "e0Infinity", "-E+5Infinity",
                "0x1.0000000000000801p0", "-0X1.0000000000000801P0", "0x1.000001p0", "0x1.0000010000000000001p0",
                "0x9b9f8ad6b7d7c502p0", "0xd93d148ca21743a6p0", "-0x.3P1025345", "0X.4F0a4fe6b5P10243", "0x1000p-1025345",
                "0." + "0".repeat(720) + "1e10245", "1" + "0".repeat(720) + "e-10245", "0." + "0".repeat(1233) + "1e12345" };
        for (String number : numbers)
            assertParsedAsByFloatAndDoubleParse(number);
        Random random = new Random(1);
        for (int i = 0; i < 10000; i++) {
            assertParsedAsByFloatAndDoubleParse(Float.toString(Float.intBitsToFloat(random.nextInt())));
            assertParsedAsByFloatAndDoubleParse(Double.toString(Double.longBitsToDouble(random.nextLong())));
            assertParsedAsByFloatAndDoubleParse(Double.toString((double) Float.intBitsToFloat(random.nextInt())));
        }
    }

    private static void assertParsedAsByFloatAndDoubleParse(String number) {
        // Parse the number from within a longer string, as the tensor parser does
        String string = "[" + number + "]";
        int start = 1, end = string.length() - 1;

        Double expectedDouble = null;
        try { expectedDouble = Double.parseDouble(number); } catch (NumberFormatException e) { }
        if (expectedDouble == null) {
            assertThrows(number, NumberFormatException.class, () -> NumberParser.parseDouble(string, start, end));
            assertThrows(number, NumberFormatException.class, () -> NumberParser.parseDouble(number));
        }
        else {
            assertEquals(number, Double.doubleToRawLongBits(expectedDouble), Double.doubleToRawLongBits(NumberParser.parseDouble(string, start, end)));
            assertEquals(number, Double.doubleToRawLongBits(expectedDouble), Double.doubleToRawLongBits(NumberParser.parseDouble(number)));
        }

        Float expectedFloat = null;
        try { expectedFloat = Float.parseFloat(number); } catch (NumberFormatException e) { }
        if (expectedFloat == null)
            assertThrows(number, NumberFormatException.class, () -> NumberParser.parseFloat(string, start, end));
        else
            assertEquals(number, Float.floatToRawIntBits(expectedFloat), Float.floatToRawIntBits(NumberParser.parseFloat(string, start, end)));
    }

}
