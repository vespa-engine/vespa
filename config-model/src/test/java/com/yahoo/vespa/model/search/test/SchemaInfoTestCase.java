// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.search.test;

import com.yahoo.document.DataType;
import com.yahoo.schema.parser.ParseException;
import com.yahoo.schema.Index;
import com.yahoo.schema.document.Attribute;
import com.yahoo.schema.document.SDField;
import com.yahoo.search.config.SchemaInfoConfig;
import com.yahoo.tensor.Tensor;
import com.yahoo.vespa.config.search.RankProfilesConfig;
import com.yahoo.vespa.model.VespaModel;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class SchemaInfoTestCase {

    @Test
    void testFieldWithAliasExporting() {
        var schemaInfoTester = new SchemaInfoTester();
        var schema = schemaInfoTester.createSchema("test");
        var field = (SDField)schema.getDocument().addField(new SDField("f1", DataType.STRING));
        field.getAliasToName().put("alias1", "f1");
        field.getAliasToName().put("alias2", "f1");
        assertEquals("""
    schema[0].name "test"
    schema[0].explanation ""
    schema[0].field[0].name "f1"
    schema[0].field[0].type "string"
    schema[0].field[0].alias[0] "alias1"
    schema[0].field[0].alias[1] "alias2"
    schema[0].field[0].attribute false
    schema[0].field[0].index false
    schema[0].field[0].bitPacked false
    schema[0].field[0].matchType NONE
    schema[0].field[0].explanation ""
    schema[0].field[0].inputExpression ""
    schema[0].field[0].predicateLowerBound -9223372036854775808
    schema[0].field[0].predicateUpperBound 9223372036854775807
    schema[0].summaryclass[0].name "default"
    schema[0].summaryclass[0].fields[0].name "documentid"
    schema[0].summaryclass[0].fields[0].type "longstring"
    schema[0].summaryclass[0].fields[0].dynamic false
    schema[0].summaryclass[0].fields[0].highlight false""",
        schemaInfoTester.schemaInfoConfig(schema));
    }

    @Test
    void testFieldsetExporting() {
        var schemaInfoTester = new SchemaInfoTester();
        var schema = schemaInfoTester.createSchema("test");
        schema.getDocument().addField(new SDField("f1", DataType.STRING));
        schema.getDocument().addField(new SDField("f2", DataType.STRING));
        schema.fieldSets().addUserFieldSetItem("fs1", "f1");
        schema.fieldSets().addUserFieldSetItem("fs1", "f2");
        schema.fieldSets().addUserFieldSetItem("fs2", "f1");
        assertEquals("""
    schema[0].name "test"
    schema[0].explanation ""
    schema[0].field[0].name "f1"
    schema[0].field[0].type "string"
    schema[0].field[0].attribute false
    schema[0].field[0].index false
    schema[0].field[0].bitPacked false
    schema[0].field[0].matchType NONE
    schema[0].field[0].explanation ""
    schema[0].field[0].inputExpression ""
    schema[0].field[0].predicateLowerBound -9223372036854775808
    schema[0].field[0].predicateUpperBound 9223372036854775807
    schema[0].field[1].name "f2"
    schema[0].field[1].type "string"
    schema[0].field[1].attribute false
    schema[0].field[1].index false
    schema[0].field[1].bitPacked false
    schema[0].field[1].matchType NONE
    schema[0].field[1].explanation ""
    schema[0].field[1].inputExpression ""
    schema[0].field[1].predicateLowerBound -9223372036854775808
    schema[0].field[1].predicateUpperBound 9223372036854775807
    schema[0].fieldset[0].name "fs1"
    schema[0].fieldset[0].field[0] "f1"
    schema[0].fieldset[0].field[1] "f2"
    schema[0].fieldset[1].name "fs2"
    schema[0].fieldset[1].field[0] "f1"
    schema[0].summaryclass[0].name "default"
    schema[0].summaryclass[0].fields[0].name "documentid"
    schema[0].summaryclass[0].fields[0].type "longstring"
    schema[0].summaryclass[0].fields[0].dynamic false
    schema[0].summaryclass[0].fields[0].highlight false""",
                     schemaInfoTester.schemaInfoConfig(schema));
    }

    @Test
    void testFieldWithIndexExporting() {
        var schemaInfoTester = new SchemaInfoTester();
        var schema = schemaInfoTester.createSchema("test");
        var field = (SDField)schema.getDocument().addField(new SDField("f1", DataType.STRING));
        var index = field.addIndex(new Index("f1Index"));
        index.addAlias("a1");
        index.addAlias("a2");
        assertEquals("""
    schema[0].name "test"
    schema[0].explanation ""
    schema[0].field[0].name "f1"
    schema[0].field[0].type "string"
    schema[0].field[0].attribute false
    schema[0].field[0].index false
    schema[0].field[0].bitPacked false
    schema[0].field[0].matchType NONE
    schema[0].field[0].explanation ""
    schema[0].field[0].inputExpression ""
    schema[0].field[0].predicateLowerBound -9223372036854775808
    schema[0].field[0].predicateUpperBound 9223372036854775807
    schema[0].field[1].name "f1Index"
    schema[0].field[1].type "string"
    schema[0].field[1].alias[0] "a1"
    schema[0].field[1].alias[1] "a2"
    schema[0].field[1].attribute false
    schema[0].field[1].index true
    schema[0].field[1].bitPacked false
    schema[0].field[1].matchType TEXT
    schema[0].field[1].explanation ""
    schema[0].field[1].inputExpression ""
    schema[0].field[1].predicateLowerBound -9223372036854775808
    schema[0].field[1].predicateUpperBound 9223372036854775807
    schema[0].summaryclass[0].name "default"
    schema[0].summaryclass[0].fields[0].name "documentid"
    schema[0].summaryclass[0].fields[0].type "longstring"
    schema[0].summaryclass[0].fields[0].dynamic false
    schema[0].summaryclass[0].fields[0].highlight false""",
                     schemaInfoTester.schemaInfoConfig(schema));
    }

    @Test
    void testFieldWithAttributeExporting() {
        var schemaInfoTester = new SchemaInfoTester();
        var schema = schemaInfoTester.createSchema("test");
        var field = (SDField)schema.getDocument().addField(new SDField("f1", DataType.INT));
        var attribute = field.addAttribute(new Attribute(schema.getName(), field.getName(), "f1Attribute", field.getDataType()));
        attribute.getAliases().add("a1");
        attribute.getAliases().add("a2");
        assertEquals("""
    schema[0].name "test"
    schema[0].explanation ""
    schema[0].field[0].name "f1"
    schema[0].field[0].type "int"
    schema[0].field[0].attribute false
    schema[0].field[0].index false
    schema[0].field[0].bitPacked false
    schema[0].field[0].matchType NONE
    schema[0].field[0].explanation ""
    schema[0].field[0].inputExpression ""
    schema[0].field[0].predicateLowerBound -9223372036854775808
    schema[0].field[0].predicateUpperBound 9223372036854775807
    schema[0].field[1].name "f1Attribute"
    schema[0].field[1].type "int"
    schema[0].field[1].alias[0] "a1"
    schema[0].field[1].alias[1] "a2"
    schema[0].field[1].attribute true
    schema[0].field[1].index false
    schema[0].field[1].bitPacked false
    schema[0].field[1].matchType NONE
    schema[0].field[1].explanation ""
    schema[0].field[1].inputExpression ""
    schema[0].field[1].predicateLowerBound -9223372036854775808
    schema[0].field[1].predicateUpperBound 9223372036854775807
    schema[0].summaryclass[0].name "default"
    schema[0].summaryclass[0].fields[0].name "documentid"
    schema[0].summaryclass[0].fields[0].type "longstring"
    schema[0].summaryclass[0].fields[0].dynamic false
    schema[0].summaryclass[0].fields[0].highlight false""",
                     schemaInfoTester.schemaInfoConfig(schema));
    }

    @Test
    void testStructFieldExporting() throws ParseException {
        var config = new SchemaInfoTester().schemaInfoConfigFor("""
                          schema test {
                              document test {
                                  struct inner {
                                      field code type string {}
                                  }
                                  struct person {
                                      field name type string {}
                                      field age type int {}
                                      field address type inner {}
                                  }
                                  field people type array<person> {
                                      indexing: summary
                                      struct-field name {
                                          indexing: attribute
                                          explanation: The name of the person
                                      }
                                      struct-field age {
                                          indexing: attribute
                                      }
                                  }
                                  field tags type map<string, int> {
                                      indexing: summary
                                      struct-field key {
                                          indexing: attribute
                                      }
                                  }
                                  field location type position {
                                      indexing: attribute
                                  }
                              }
                          }
                          """);
        assertEquals(List.of("location_zcurve",
                             "people", "people.name", "people.age", "people.address", "people.address.code",
                             "tags", "tags.key", "tags.value",
                             "location"),
                     config.field().stream().map(SchemaInfoConfig.Schema.Field::name).toList());

        var name = field("people.name", config);
        assertEquals("string", name.type());
        assertTrue(name.attribute());
        assertFalse(name.index());
        assertEquals(SchemaInfoConfig.Schema.Field.MatchType.WORD, name.matchType());
        assertEquals("The name of the person", name.explanation());

        var age = field("people.age", config);
        assertEquals("int", age.type());
        assertTrue(age.attribute());
        assertEquals(SchemaInfoConfig.Schema.Field.MatchType.NONE, age.matchType());

        var code = field("people.address.code", config);
        assertFalse(code.attribute());
        assertFalse(code.index());

        assertTrue(field("tags.key", config).attribute());
        assertFalse(field("tags.value", config).attribute());
    }

    @Test
    void testStructFieldAliasExporting() throws ParseException {
        var config = new SchemaInfoTester().schemaInfoConfigFor("""
                          schema test {
                              document test {
                                  struct person {
                                      field name type string {}
                                      field age type int {}
                                  }
                                  field people type array<person> {
                                      indexing: summary
                                      struct-field name {
                                          indexing: attribute
                                          alias: person_name
                                      }
                                      struct-field age {
                                          indexing: attribute
                                          attribute {
                                              alias: person_age
                                          }
                                      }
                                  }
                              }
                          }
                          """);
        assertEquals(List.of("person_name"), field("people.name", config).alias());
        assertEquals(List.of("person_age"), field("people.age", config).alias());
    }

    @Test
    void testInputExpressionExporting() throws ParseException {
        var config = new SchemaInfoTester().schemaInfoConfigFor("""
                          schema test {
                              document test {
                                  field title type string {
                                      indexing: index
                                  }
                                  field body type string {
                                      indexing: index
                                  }
                              }
                              field body_embedding type tensor<float>(x[4]) {
                                  indexing: input body | embed bert | attribute | summary
                              }
                              field title_embedding type tensor<float>(x[4]) {
                                  indexing: input title | embed e5 | attribute
                              }
                              field default_embedding type tensor<float>(x[4]) {
                                  indexing: input title | embed | attribute
                              }
                          }
                          """);
        assertEquals("", field("title", config).inputExpression());
        assertEquals("", field("body", config).inputExpression());
        assertEquals("embed(bert, @input)", field("body_embedding", config).inputExpression());
        assertEquals("embed(e5, @input)", field("title_embedding", config).inputExpression());
        assertEquals("embed(@input)", field("default_embedding", config).inputExpression());
    }

    private SchemaInfoConfig.Schema.Field field(String name, SchemaInfoConfig.Schema schema) {
        return schema.field().stream().filter(f -> f.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void testPredicateBoundsExporting() throws ParseException {
        var config = new SchemaInfoTester().schemaInfoConfigFor("""
                          schema test {
                              document test {
                                  field bounded type predicate {
                                      indexing: attribute
                                      index {
                                          arity: 2
                                          lower-bound: 3
                                          upper-bound: 200
                                      }
                                  }
                                  field upperOnly type predicate {
                                      indexing: attribute
                                      index {
                                          arity: 2
                                          upper-bound: 200
                                      }
                                  }
                                  field unbounded type predicate {
                                      indexing: attribute
                                      index {
                                          arity: 2
                                      }
                                  }
                                  field number type int {
                                      indexing: attribute
                                  }
                              }
                          }
                          """);
        assertPredicateBounds(3, 200, "bounded", config);
        assertPredicateBounds(Long.MIN_VALUE, 200, "upperOnly", config);
        assertPredicateBounds(Long.MIN_VALUE, Long.MAX_VALUE, "unbounded", config);
        assertPredicateBounds(Long.MIN_VALUE, Long.MAX_VALUE, "number", config); // the defaults, not used
    }

    private void assertPredicateBounds(long lowerBound, long upperBound, String fieldName, SchemaInfoConfig.Schema schema) {
        assertEquals(lowerBound, field(fieldName, schema).predicateLowerBound(), "Lower bound of " + fieldName);
        assertEquals(upperBound, field(fieldName, schema).predicateUpperBound(), "Upper bound of " + fieldName);
    }

    @Test
    void testMatchTypeExporting() throws ParseException {
        var config = new SchemaInfoTester().schemaInfoConfigFor("""
                          schema test {
                              document test {
                                  field text type string {
                                      indexing: index
                                  }
                                  field implicitWord type array<string> {
                                      indexing: attribute
                                  }
                                  field word type string {
                                      indexing: index
                                      match: word
                                  }
                                  field exact type string {
                                      indexing: index
                                      match: exact
                                  }
                                  field gram type string {
                                      indexing: index
                                      match: gram
                                  }
                                  field number type int {
                                      indexing: attribute
                                  }
                              }
                          }
                          """);
        assertMatchType(SchemaInfoConfig.Schema.Field.MatchType.TEXT, "text", config);
        assertMatchType(SchemaInfoConfig.Schema.Field.MatchType.WORD, "implicitWord", config);
        assertMatchType(SchemaInfoConfig.Schema.Field.MatchType.WORD, "word", config);
        assertMatchType(SchemaInfoConfig.Schema.Field.MatchType.EXACT, "exact", config);
        assertMatchType(SchemaInfoConfig.Schema.Field.MatchType.GRAM, "gram", config);
        assertMatchType(SchemaInfoConfig.Schema.Field.MatchType.NONE, "number", config);
    }

    @Test
    void testSummaryFieldHighlightExporting() throws ParseException {
        var config = new SchemaInfoTester().schemaInfoConfigFor("""
                          schema test {
                              document test {
                                  field plain type string {
                                      indexing: index | summary
                                  }
                                  field bolded type string {
                                      indexing: index | summary
                                      bolding: on
                                  }
                                  field teaser type string {
                                      indexing: index | summary
                                      summary: dynamic
                                  }
                                  field boldedTeaser type string {
                                      indexing: index | summary
                                      summary: dynamic
                                      bolding: on
                                  }
                                  field elements type array<string> {
                                      indexing: attribute | summary
                                      summary: matched-elements-only
                                  }
                              }
                          }
                          """);
        var summary = config.summaryclass().stream()
                            .filter(s -> s.name().equals("default")).findFirst().orElseThrow();
        assertSummaryField(false, false, "plain", summary);
        assertSummaryField(true, true, "bolded", summary);
        assertSummaryField(true, true, "teaser", summary);
        assertSummaryField(true, true, "boldedTeaser", summary);
        assertSummaryField(true, false, "elements", summary);
    }

    private void assertSummaryField(boolean dynamic, boolean highlight, String fieldName,
                                    SchemaInfoConfig.Schema.Summaryclass summary) {
        var field = summary.fields().stream().filter(f -> f.name().equals(fieldName)).findFirst().orElseThrow();
        assertEquals(dynamic, field.dynamic(), "dynamic of " + fieldName);
        assertEquals(highlight, field.highlight(), "highlight of " + fieldName);
    }

    private void assertMatchType(SchemaInfoConfig.Schema.Field.MatchType.Enum expected, String fieldName,
                                 SchemaInfoConfig.Schema schema) {
        var field = schema.field().stream().filter(f -> f.name().equals(fieldName)).findFirst().orElseThrow();
        assertEquals(expected, field.matchType(), "Match type of " + fieldName);
    }

    /** Schema-info should contain all schemas, independent of clusters. */
    @Test
    void requireThatSchemaInfoIsAvailable() {
        String inputs =
                "  rank-profile inputs {" +
                        "    inputs {" +
                        "      query(foo) tensor<float>(x[10])\n"+
                        "      query(bar) tensor(key{},x[1000])\n"+
                        "      query(myDouble1) double: 0.5\n"+
                        "      query(myDouble2) tensor()\n"+
                        "      query(myMap) tensor(key{}): { label1:1.0,\n \"label2\": 2.0, 'label3': 3.0 }\n"+
                        "      query(myVector1) tensor(x[3]):\n\n[1 ,2.0,3]\n"+
                        "      query(myVector2) tensor(x[3]):{{x:0}:1,{x: 1}: 2 , { x:2}:3.0 }\n"+
                        "      query(myMatrix) tensor(x[2],y[3]):[[1.0, 2.0, 3.0], [4.0, 5.0, 6.0]]\n"+
                        "      query(myMixed1) tensor(key{},x[2]): { key1:[-1.0, 1.1], key2: [1,2]}\n"+
                        "      query(myMixed2) tensor(k1{},k2{},x[2]): { {k1:l1,k2:l1}:[-1.0, 1.1], {k1:l1,k2:l2}: [1,2]}\n"+
                        "    }" +
                        "  }";
        List<String> schemas = List.of("type1", "type2");
        var tester = new SchemaTester();
        var model = tester.createModelWithRankProfile(inputs, schemas);
        assertSchemaInfo("container/searchchains/chain/test/component/com.yahoo.prelude.cluster.ClusterSearcher", model, tester);
        assertSchemaInfo("container", model, tester);
    }

    private void assertSchemaInfo(String configId, VespaModel model, SchemaTester tester) {
        {
            SchemaInfoConfig schemaInfoConfig = model.getConfig(SchemaInfoConfig.class, configId);
            RankProfilesConfig rankProfilesConfig = model.getConfig(RankProfilesConfig.class, "test/search/cluster.test/type1");

            assertEquals(2, schemaInfoConfig.schema().size());

            { // type1
                SchemaInfoConfig.Schema schema = schemaInfoConfig.schema(0);
                assertEquals("type1", schema.name());

                assertEquals(7, schema.rankprofile().size());
                tester.assertRankProfile(schema, 0, "default", false, false);
                tester.assertRankProfile(schema, 1, "unranked", false, false);
                tester.assertRankProfile(schema, 2, "staticrank", false, false);
                tester.assertRankProfile(schema, 3, "summaryfeatures", true, false);
                tester.assertRankProfile(schema, 4, "inheritedsummaryfeatures", true, false);
                tester.assertRankProfile(schema, 5, "rankfeatures", false, true);

                var schemaInfoProfile = tester.assertRankProfile(schema, 6, "inputs", false, false);
                assertEquals(10, schemaInfoProfile.input().size());
                var rankProfilesProfile = rankProfilesConfig.rankprofile().get(6);
                assertEquals("inputs", rankProfilesProfile.name());
                assertInput("query(foo)", "tensor<float>(x[10])", null, 0, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(bar)", "tensor(key{},x[1000])", null, 1, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(myDouble1)", "tensor()", "0.5", 2, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(myDouble2)", "tensor()", null, 3, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(myMap)", "tensor(key{})", "tensor(key{}):{{key:label1}:1.0, {key:label2}:2.0, {key:label3}:3.0}", 4, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(myVector1)", "tensor(x[3])", "tensor(x[3]):{{x:0}:1.0, {x:1}:2.0, {x:2}:3.0}", 5, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(myVector2)", "tensor(x[3])", "tensor(x[3]):{{x:0}:1.0, {x:1}:2.0, {x:2}:3.0}", 6, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(myMatrix)", "tensor(x[2],y[3])", "tensor(x[2],y[3]):{{x:0,y:0}:1.0, {x:0,y:1}:2.0, {x:0,y:2}:3.0, {x:1,y:0}:4.0, {x:1,y:1}:5.0, {x:1,y:2}:6.0}", 7, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(myMixed1)", "tensor(key{},x[2])", "tensor(key{},x[2]):{{key:key1,x:0}:-1.0, {key:key1,x:1}:1.1, {key:key2,x:0}:1.0, {key:key2,x:1}:2.0}", 8, schemaInfoProfile, rankProfilesProfile);
                assertInput("query(myMixed2)", "tensor(k1{},k2{},x[2])", "tensor(k1{},k2{},x[2]):{{k1:l1,k2:l1,x:0}:-1.0, {k1:l1,k2:l1,x:1}:1.1, {k1:l1,k2:l2,x:0}:1.0, {k1:l1,k2:l2,x:1}:2.0}", 9, schemaInfoProfile, rankProfilesProfile);

                assertEquals(2, schema.summaryclass().size());
                assertEquals("default", schema.summaryclass(0).name());
                assertEquals("attributeprefetch", schema.summaryclass(1).name());
                tester.assertSummaryField(schema, 0, 0, "f1", "longstring", true);
                tester.assertSummaryField(schema, 0, 1, "f2", "integer", false);
            }
            { // type2
                SchemaInfoConfig.Schema schema = schemaInfoConfig.schema(1);
                assertEquals("type2", schema.name());
            }
        }
    }

    private void assertInput(String name, String type, String defaultValue,
                             int index,
                             SchemaInfoConfig.Schema.Rankprofile schemaInfoProfile,
                             RankProfilesConfig.Rankprofile rankProfilesProfile) {
        assertEquals(name, schemaInfoProfile.input(index).name());
        assertEquals(type, schemaInfoProfile.input(index).type());
        if (defaultValue == null)
            assertEquals("", schemaInfoProfile.input(index).defaultValue());
        else
            assertEquals(Tensor.from(type, defaultValue), Tensor.from(schemaInfoProfile.input(index).defaultValue()));
        if (defaultValue != null) {
            boolean found = false;
            for (var property : rankProfilesProfile.fef().property()) {
                if (property.name().equals(name)) {
                    assertEquals(defaultValue, property.value());
                    found = true;
                }
            }
            if ( ! found)
                fail("Missing property " + name);
        }
    }

}
