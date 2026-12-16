// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.derived;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author arnej
 */
public class ConfigFileNormalizerTestCase {

    @Test
    void testIndexesAreRemovedAndDefaultBooleansDropped() {
        var normalizer = new ConfigFileNormalizer(new String[] {
                "namespace=test",
                "## A comment default=true",
                "a[].name string",
                "a[].on bool default=true # trailing comment",
                "a[].off bool default=false",
                "a[].nodefault bool",
                "a[].b[].flag bool default=false restart",
                "m{}.flag bool default=true",
                "a[].m{}.v[] int",
                "top bool default=false"
        });
        String content = """
                         a[0].name "x[1]"
                         a[0].on true
                         a[0].off false
                         a[0].nodefault false

                         a[1].name "y"
                         a[1].on false
                         a[1].off true
                         a[1].nodefault true
                         a[1].b[0].flag false
                         a[1].b[1].flag true
                         m{"k[0]"}.flag true
                         m{"k[0]"}.flag false
                         m{[document]}.flag true
                         m{plain}.flag false
                         m{"a b"}.flag true
                         m{"a \\" }"}.flag false
                         a[3].m{"c d"}.v[2] 2
                         a[2].m{[x]}.v[3] 1
                         top false
                         """;
        assertEquals("""
                     a[].name "x[1]"
                     a[].nodefault false
                     a[].name "y"
                     a[].on false
                     a[].off true
                     a[].nodefault true
                     a[].b[].flag true
                     m{"k[0]"}.flag false
                     m{plain}.flag false
                     m{"a \\" }"}.flag false
                     a[].m{"c d"}.v[] 2
                     a[].m{[x]}.v[] 1
                     """,
                     normalizer.normalize(content));
    }

    @Test
    void testDefinitionIsFoundFromFileName() {
        String content = """
                         schema[0].summaryclass[0].fields[0].name "f"
                         schema[0].summaryclass[0].fields[0].dynamic false
                         schema[0].summaryclass[0].fields[0].highlight true
                         """;
        assertEquals("""
                     schema[].summaryclass[].fields[].name "f"
                     schema[].summaryclass[].fields[].highlight true
                     """,
                     ConfigFileNormalizer.forFile("schema-info.cfg").normalize(content));
        assertEquals("""
                     schema[].summaryclass[].fields[].name "f"
                     schema[].summaryclass[].fields[].dynamic false
                     schema[].summaryclass[].fields[].highlight true
                     """,
                     ConfigFileNormalizer.forFile("unknown.cfg").normalize(content));
    }

}
