// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.derived;

import com.yahoo.schema.ApplicationBuilder;
import com.yahoo.schema.parser.ParseException;
import com.yahoo.search.config.IndexInfoConfig;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.stream.Collectors;

import static com.yahoo.config.model.test.TestUtil.joinLines;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests aliases of struct fields.
 */
public class StructFieldAliasTestCase {

    @Test
    void testStructFieldAliasesReferToTheFullFieldName() throws ParseException {
        var aliases = indexInfoAliases(joinLines("schema test {",
                                                 "  document test {",
                                                 "    struct s {",
                                                 "      field sentiment type int {}",
                                                 "      field label type string {}",
                                                 "    }",
                                                 "    field plain type s {",
                                                 "      struct-field sentiment {",
                                                 "        indexing: attribute",
                                                 "        alias: my_sentiment",
                                                 "      }",
                                                 "    }",
                                                 "    field elements type array<s> {",
                                                 "      indexing: summary",
                                                 "      struct-field sentiment {",
                                                 "        indexing: attribute",
                                                 "        alias: element_sentiment",
                                                 "      }",
                                                 "      struct-field label {",
                                                 "        indexing: attribute",
                                                 "        attribute {",
                                                 "          alias: element_label",
                                                 "        }",
                                                 "      }",
                                                 "    }",
                                                 "    field by_key type map<string, s> {",
                                                 "      indexing: summary",
                                                 "      struct-field value.sentiment {",
                                                 "        indexing: attribute",
                                                 "        alias: value_sentiment",
                                                 "      }",
                                                 "    }",
                                                 "  }",
                                                 "}"));
        assertEquals(Map.of("my_sentiment", "plain.sentiment",
                            "element_sentiment", "elements.sentiment",
                            "element_label", "elements.label",
                            "value_sentiment", "by_key.value.sentiment"),
                     aliases);
    }

    @Test
    void testStructFieldAliasMustReferToTheStructField() {
        var exception = assertThrows(ParseException.class, () ->
                ApplicationBuilder.createFromString(joinLines("schema test {",
                                                              "  document test {",
                                                              "    struct s {",
                                                              "      field a type int {}",
                                                              "    }",
                                                              "    field f1 type array<s> {",
                                                              "      indexing: summary",
                                                              "      struct-field a {",
                                                              "        indexing: attribute",
                                                              "        alias other: my_alias",
                                                              "      }",
                                                              "    }",
                                                              "  }",
                                                              "}")));
        assertTrue(exception.getMessage().contains("Encountered \" <IDENTIFIER> \"other\""),
                   exception.getMessage());
    }

    @Test
    void testStructFieldAliasMustBeUnique() {
        assertAliasFails("alias: f2",
                         "For schema 'test': alias 'f2' is illegal since it is the name of an attribute.");
        assertAliasFails("alias: f3",
                         "For schema 'test': alias 'f3' is illegal since it is the name of a field.");
        assertAliasFails("alias: f2_alias",
                         "For schema 'test': alias 'f2_alias' specified more than once.");
    }

    private static Map<String, String> indexInfoAliases(String sd) throws ParseException {
        var schema = ApplicationBuilder.createFromString(sd).getSchema();
        var builder = new IndexInfoConfig.Builder();
        new IndexInfo(schema, false).getConfig(builder);
        return builder.build().indexinfo(0).alias().stream()
                      .collect(Collectors.toMap(IndexInfoConfig.Indexinfo.Alias::alias,
                                                IndexInfoConfig.Indexinfo.Alias::indexname));
    }

    private static void assertAliasFails(String alias, String expectedMessage) {
        var exception = assertThrows(IllegalArgumentException.class, () ->
                ApplicationBuilder.createFromString(joinLines("schema test {",
                                                              "  document test {",
                                                              "    struct s {",
                                                              "      field a type int {}",
                                                              "    }",
                                                              "    field f1 type array<s> {",
                                                              "      indexing: summary",
                                                              "      struct-field a {",
                                                              "        indexing: attribute",
                                                              "        " + alias,
                                                              "      }",
                                                              "    }",
                                                              "    field f2 type int {",
                                                              "      indexing: attribute",
                                                              "      alias: f2_alias",
                                                              "    }",
                                                              "    field f3 type int {",
                                                              "      indexing: summary",
                                                              "    }",
                                                              "  }",
                                                              "}")));
        assertEquals(expectedMessage, exception.getMessage());
    }

}
