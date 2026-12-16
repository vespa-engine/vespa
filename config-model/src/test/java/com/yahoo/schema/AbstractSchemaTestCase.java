// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema;

import com.yahoo.io.IOUtils;
import com.yahoo.schema.derived.ConfigFileNormalizer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static helpers.CompareConfigTestHelper.assertSerializedConfigEquals;
import static helpers.CompareConfigTestHelper.assertSerializedConfigFileEquals;

public abstract class AbstractSchemaTestCase {

    protected static void assertConfigFile(String filename, String cfg) throws IOException {
        IOUtils.writeFile(filename + ".actual", cfg, false);
        if (! cfg.endsWith("\n")) {
            IOUtils.writeFile(filename + ".actual", "\n", true);
        }
        assertSerializedConfigFileEquals(filename, cfg);
    }

    /**
     * Asserts that the given config files are equal after normalizing both with {@link ConfigFileNormalizer},
     * which removes array indexes and boolean values equal to their defaults.
     * The normalized actual file is written next to cfgFile, with ".normalized" appended to its name.
     * If updateOnAssert is true, a differing expected file is overwritten by the normalized actual file instead.
     */
    protected static void assertConfigFiles(String expectedFile,
                                            String cfgFile,
                                            boolean orderMatters,
                                            boolean updateOnAssert) throws IOException {
        String expected = ConfigFileNormalizer.normalize(Path.of(expectedFile));
        String actual = ConfigFileNormalizer.normalize(Path.of(cfgFile));
        Files.writeString(Path.of(cfgFile + ".normalized"), actual);
        try {
            assertSerializedConfigEquals(expected, actual, orderMatters);
        } catch (AssertionError e) {
            if (updateOnAssert) {
                Files.writeString(Path.of(expectedFile), actual);
                System.err.println(e.getMessage() + " [not equal files: >>>"+expectedFile+"<<< and >>>"+cfgFile+"<<< in assertConfigFiles]");
                return;
            }
            throw new AssertionError(e.getMessage() + " [not equal files: >>>"+expectedFile+"<<< and >>>"+cfgFile+"<<< in assertConfigFiles]", e);
        }
    }

}
