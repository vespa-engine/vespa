// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.processing;

import com.yahoo.config.application.api.DeployLogger;
import com.yahoo.config.model.application.provider.BaseDeployLogger;
import com.yahoo.search.query.profile.types.FieldDescription;
import com.yahoo.search.query.profile.types.QueryProfileType;
import com.yahoo.search.query.profile.types.TensorFieldType;
import com.yahoo.schema.RankProfile;
import com.yahoo.schema.RankProfileRegistry;
import com.yahoo.schema.ApplicationBuilder;
import com.yahoo.searchlib.rankingexpression.ExpressionFunction;
import com.yahoo.searchlib.rankingexpression.RankingExpression;
import com.yahoo.searchlib.rankingexpression.rule.ReferenceNode;
import com.yahoo.tensor.TensorType;
import com.yahoo.vespa.model.container.search.QueryProfiles;
import com.yahoo.yolean.Exceptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.stream.Collectors;

import static com.yahoo.config.model.test.TestUtil.joinLines;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * @author bratseth
 */
public class RankingExpressionTypeResolverTestCase {

    @Test
    void tensorFirstPhaseMustProduceDouble() throws Exception {
        try {
            ApplicationBuilder builder = new ApplicationBuilder();
            builder.addSchema(joinLines(
                    "search test {",
                    "  document test { ",
                    "    field a type tensor(x[10],y[3]) {",
                    "      indexing: attribute",
                    "    }",
                    "  }",
                    "  rank-profile my_rank_profile {",
                    "    first-phase {",
                    "      expression: attribute(a)",
                    "    }",
                    "  }",
                    "}"
            ));
            builder.build(true);
            fail("Expected exception");
        }
        catch (IllegalArgumentException expected) {
            assertEquals("In schema 'test', rank profile 'my_rank_profile': The first-phase expression must produce a double (a tensor with no dimensions), but produces tensor(x[10],y[3])",
                    Exceptions.toMessageString(expected));
        }
    }


    @Test
    void tensorFirstPhaseFromConstantMustProduceDouble() throws Exception {
        try {
            ApplicationBuilder builder = new ApplicationBuilder();
            builder.addSchema(joinLines(
                    "schema test {",
                    "  document test { ",
                    "    field a type tensor(d0[3]) {",
                    "      indexing: attribute",
                    "    }",
                    "  }",
                    "  rank-profile my_rank_profile {",
                    "    function my_func() {",
                    "      x_tensor*2.0",
                    "    }",
                    "    function inline other_func() {",
                    "      z_tensor+3.0",
                    "    }",
                    "    first-phase {",
                    "      expression: reduce(attribute(a),sum,d0)+y_tensor+my_func+other_func",
                    "    }",
                    "    constants {",
                    "      x_tensor {", // legacy form
                    "        type: tensor(x{})",
                    "        value: { {x:bar}:17 }",
                    "      }",
                    "      y_tensor tensor(y{}):{{y:foo}:42 }",
                    "      z_tensor tensor(z{}):{qux:666}",
                    "    }",
                    "  }",
                    "}"
            ));
            builder.build(true);
            fail("Expected exception");
        }
        catch (IllegalArgumentException expected) {
            assertEquals("In schema 'test', rank profile 'my_rank_profile': The first-phase expression must produce a double (a tensor with no dimensions), but produces tensor(x{},y{},z{})",
                    Exceptions.toMessageString(expected));
        }
    }


    @Test
    void tensorSecondPhaseMustProduceDouble() throws Exception {
        try {
            ApplicationBuilder builder = new ApplicationBuilder();
            builder.addSchema(joinLines(
                    "search test {",
                    "  document test { ",
                    "    field a type tensor(x[10],y[3]) {",
                    "      indexing: attribute",
                    "    }",
                    "  }",
                    "  rank-profile my_rank_profile {",
                    "    first-phase {",
                    "      expression: sum(attribute(a))",
                    "    }",
                    "    second-phase {",
                    "      expression: attribute(a)",
                    "    }",
                    "  }",
                    "}"
            ));
            builder.build(true);
            fail("Expected exception");
        }
        catch (IllegalArgumentException expected) {
            assertEquals("In schema 'test', rank profile 'my_rank_profile': The second-phase expression must produce a double (a tensor with no dimensions), but produces tensor(x[10],y[3])",
                    Exceptions.toMessageString(expected));
        }
    }

    @Test
    void tensorConditionsMustHaveTypeCompatibleBranches() throws Exception {
        try {
            ApplicationBuilder schemaBuilder = new ApplicationBuilder();
            schemaBuilder.addSchema(joinLines(
                    "search test {",
                    "  document test { ",
                    "    field a type tensor(x[10],y[5]) {",
                    "      indexing: attribute",
                    "    }",
                    "    field b type tensor(z[10]) {",
                    "      indexing: attribute",
                    "    }",
                    "  }",
                    "  rank-profile my_rank_profile {",
                    "    first-phase {",
                    "      expression: sum(if(1>0, attribute(a), attribute(b)))",
                    "    }",
                    "  }",
                    "}"
            ));
            schemaBuilder.build(true);
            fail("Expected exception");
        }
        catch (IllegalArgumentException expected) {
            assertEquals("In schema 'test', rank profile 'my_rank_profile': The first-phase expression is invalid: An if expression must produce compatible types in both alternatives, but the 'true' type is tensor(x[10],y[5]) while the 'false' type is tensor(z[10])" +
                    "\n'true' branch: attribute(a)" +
                    "\n'false' branch: attribute(b)",
                    Exceptions.toMessageString(expected));
        }
    }

    @Test
    void testFunctionInvocationTypes() throws Exception {
        RankProfileRegistry rankProfileRegistry = new RankProfileRegistry();
        ApplicationBuilder builder = new ApplicationBuilder(rankProfileRegistry);
        builder.addSchema(joinLines(
                "search test {",
                "  document test { ",
                "    field a type tensor(x[10],y[3]) {",
                "      indexing: attribute",
                "    }",
                "    field b type tensor(z[10]) {",
                "      indexing: attribute",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    function macro1(attribute_to_use) {",
                "      attribute(attribute_to_use)",
                "    }",
                "    summary-features {",
                "      macro1(a)",
                "      macro1(b)",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
        RankProfile profile =
                builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        assertEquals(TensorType.fromSpec("tensor(x[10],y[3])"),
                summaryFeatures(profile).get("macro1(a)").type(profile.typeContext(builder.getQueryProfileRegistry())));
        assertEquals(TensorType.fromSpec("tensor(z[10])"),
                summaryFeatures(profile).get("macro1(b)").type(profile.typeContext(builder.getQueryProfileRegistry())));
    }

    @Test
    void testTensorFunctionInvocationTypes_Nested() throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "search test {",
                "  document test { ",
                "    field a type tensor(x[10],y[1]) {",
                "      indexing: attribute",
                "    }",
                "    field b type tensor(z[10]) {",
                "      indexing: attribute",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    function return_a() {",
                "      return_first(attribute(a), attribute(b))",
                "    }",
                "    function return_b() {",
                "      return_second(attribute(a), attribute(b))",
                "    }",
                "    function return_first(e1, e2) {",
                "      e1",
                "    }",
                "    function return_second(e1, e2) {",
                "      return_first(e2, e1)",
                "    }",
                "    summary-features {",
                "      return_a",
                "      return_b",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
        RankProfile profile =
                builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        assertEquals(TensorType.fromSpec("tensor(x[10],y[1])"),
                summaryFeatures(profile).get("return_a").type(profile.typeContext(builder.getQueryProfileRegistry())));
        assertEquals(TensorType.fromSpec("tensor(z[10])"),
                summaryFeatures(profile).get("return_b").type(profile.typeContext(builder.getQueryProfileRegistry())));
    }

    @Test
    void testAttributeInvocationViaBoundIdentifier() throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "search newsarticle {",
                "    document newsarticle {",
                "        field title type string {",
                "            indexing {",
                "                input title | index",
                "            }",
                "            weight: 30",
                "        }",
                "        field usstaticrank type int {",
                "            indexing: summary | attribute",
                "        }",
                "        field eustaticrank type int {",
                "            indexing: summary | attribute",
                "        }",
                "    }",
                "    rank-profile default {",
                "        macro newsboost() { ",
                "            200 * matches(title)",
                "        }",
                "        macro commonboost(mystaticrank) { ",
                "            attribute(mystaticrank) + newsboost",
                "        }",
                "        macro commonfirstphase(mystaticrank) { ",
                "            expression: nativeFieldMatch(title) + commonboost(mystaticrank) ",
                "        }",
                "        first-phase { expression: commonfirstphase(usstaticrank) }",
                "    }",
                "    rank-profile eurank inherits default {",
                "        first-phase { expression: commonfirstphase(eustaticrank) }",
                "    }",
                "}"));
        builder.build(true);
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "eurank");
    }

    @Test
    void testTensorFunctionInvocationTypes_NestedSameName() throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "search test {",
                "  document test { ",
                "    field a type tensor(x[10],y[1]) {",
                "      indexing: attribute",
                "    }",
                "    field b type tensor(z[10]) {",
                "      indexing: attribute",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    function return_a() {",
                "      return_first(attribute(a), attribute(b))",
                "    }",
                "    function return_b() {",
                "      return_second(attribute(a), attribute(b))",
                "    }",
                "    function return_first(e1, e2) {",
                "      just_return(e1)",
                "    }",
                "    function just_return(e1) {",
                "      e1",
                "    }",
                "    function return_second(e1, e2) {",
                "      return_first(e2+0, e1)",
                "    }",
                "    summary-features {",
                "      return_a",
                "      return_b",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
        RankProfile profile =
                builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        assertEquals(TensorType.fromSpec("tensor(x[10],y[1])"),
                summaryFeatures(profile).get("return_a").type(profile.typeContext(builder.getQueryProfileRegistry())));
        assertEquals(TensorType.fromSpec("tensor(z[10])"),
                summaryFeatures(profile).get("return_b").type(profile.typeContext(builder.getQueryProfileRegistry())));
    }

    @Test
    void testTensorFunctionInvocationTypes_viaFuncWithExpr() throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "search test {",
                "    document test {",
                "        field t1 type tensor<float>(y{}) { indexing: attribute | summary }",
                "        field t2 type tensor<float>(x{}) { indexing: attribute | summary }",
                "    }",
                "    rank-profile test {",
                "        function my_func(t) { sum(t, x) + 1 }",
                "        function test_func_via_func_with_expr() { call_func_with_expr( attribute(t1), attribute(t2) ) }",
                "        function call_func_with_expr(a, b) { my_func( a * b ) }",
                "        summary-features { test_func_via_func_with_expr }",
                "    }",
                "}"));
        builder.build(true);
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "test");
        assertEquals(TensorType.fromSpec("tensor<float>(y{})"),
                summaryFeatures(profile).get("test_func_via_func_with_expr").type(profile.typeContext(builder.getQueryProfileRegistry())));
    }

    @Test
    void importedFieldsAreAvailable() throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "search parent {",
                "  document parent {",
                "    field a type tensor(x[5],y[1000]) {",
                "      indexing: attribute",
                "    }",
                "  }",
                "}"
        ));
        builder.addSchema(joinLines(
                "search child {",
                "  document child { ",
                "    field ref type reference<parent> {",
                "indexing: attribute | summary",
                "    }",
                "  }",
                "  import field ref.a as imported_a {}",
                "  rank-profile my_rank_profile {",
                "    first-phase {",
                "      expression: sum(attribute(imported_a))",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
    }

    @Test
    void undeclaredQueryFeaturesAreAccepted() throws Exception {
        InspectableDeployLogger logger = new InspectableDeployLogger();
        ApplicationBuilder builder = new ApplicationBuilder(logger);
        builder.addSchema(joinLines(
                "search test {",
                "  document test { ",
                "    field anyfield type double {" +
                        "      indexing: attribute",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    first-phase {",
                "      expression: query(foo) + f() + sum(attribute(anyfield))",
                "    }",
                "    function f() {",
                "      query(bar) + query(baz)",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
        String message = logger.findMessage("The following query features");
        assertNull(message);
    }

    @Test
    void undeclaredQueryFeaturesAreNotAcceptedWhenStrict() throws Exception {
        try {
            InspectableDeployLogger logger = new InspectableDeployLogger();
            ApplicationBuilder builder = new ApplicationBuilder(logger);
            builder.addSchema(joinLines(
                    "search test {",
                    "  document test { ",
                    "    field anyfield type double {" +
                            "      indexing: attribute",
                    "    }",
                    "  }",
                    "  rank-profile my_rank_profile {",
                    "    strict: true" +
                            "    first-phase {",
                    "      expression: query(foo) + f() + sum(attribute(anyfield))",
                    "    }",
                    "    function f() {",
                    "      query(bar) + query(baz)",
                    "    }",
                    "  }",
                    "}"
            ));
            builder.build(true);
        }
        catch (IllegalArgumentException e) {
            assertEquals("In schema 'test', rank profile 'my_rank_profile': rank profile 'my_rank_profile' " +
                         "is strict but is missing a declaration of inputs [query(bar), query(baz), query(foo)]",
                         Exceptions.toMessageString(e));
        }
    }

    @Test
    void undeclaredQueryFeaturesAreAcceptedWithWarningWhenUsingTensors() throws Exception {
        InspectableDeployLogger logger = new InspectableDeployLogger();
        ApplicationBuilder builder = new ApplicationBuilder(logger);
        builder.addSchema(joinLines(
                "search test {",
                "  document test { ",
                "    field anyfield type tensor(d[2]) {",
                "      indexing: attribute",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    first-phase {",
                "      expression: query(foo) + f() + sum(attribute(anyfield))",
                "    }",
                "    function f() {",
                "      query(bar) + query(baz)",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
        String message = logger.findMessage("The following inputs");
        assertNotNull(message);
        assertEquals("WARNING: The following inputs used in rank profile 'my_rank_profile' are not declared and " +
                     "will be interpreted as scalars, not tensors: [query(bar), query(baz), query(foo)]",
                     message);
    }

    @Test
    void requireThatUsingArrayWarns() throws Exception {
        InspectableDeployLogger logger = new InspectableDeployLogger();
        ApplicationBuilder builder = new ApplicationBuilder(logger);
        builder.addSchema(joinLines(
                "search test {",
                "  document test { ",
                "    field foo type array<float> {",
                "      indexing: attribute",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    first-phase {",
                "      expression: map(attribute(foo), f(x)(42*x))",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
        String message = logger.findMessage("collection");
        assertNotNull(message);
        assertEquals("WARNING: Using attribute(foo) collectiontype: ARRAY in ranking expression will always evaluate to 0.0", message);
    }

    @Test
    void requireThatUsingWsetWarns() throws Exception {
        InspectableDeployLogger logger = new InspectableDeployLogger();
        ApplicationBuilder builder = new ApplicationBuilder(logger);
        builder.addSchema(joinLines(
                "search test {",
                "  document test { ",
                "    field foo type weightedset<int> {",
                "      indexing: attribute",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    first-phase {",
                "      expression: attribute(foo)",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
        String message = logger.findMessage("collection");
        assertNotNull(message);
        assertEquals("WARNING: Using attribute(foo) collectiontype: WEIGHTEDSET in ranking expression will always evaluate to 0.0", message);
    }

    @Test
    void noWarningWhenUsingTensorsWhenQueryFeaturesAreDeclared() throws Exception {
        InspectableDeployLogger logger = new InspectableDeployLogger();
        ApplicationBuilder builder = new ApplicationBuilder(logger);
        QueryProfileType myType = new QueryProfileType("mytype");
        myType.addField(new FieldDescription("rank.feature.query(foo)",
                        new TensorFieldType(TensorType.fromSpec("tensor(d[2])"))),
                builder.getQueryProfileRegistry().getTypeRegistry());
        myType.addField(new FieldDescription("rank.feature.query(bar)",
                        new TensorFieldType(TensorType.fromSpec("tensor(d[2])"))),
                builder.getQueryProfileRegistry().getTypeRegistry());
        myType.addField(new FieldDescription("rank.feature.query(baz)",
                        new TensorFieldType(TensorType.fromSpec("tensor(d[2])"))),
                builder.getQueryProfileRegistry().getTypeRegistry());
        builder.getQueryProfileRegistry().getTypeRegistry().register(myType);
        builder.addSchema(joinLines(
                "search test {",
                "  document test { ",
                "    field anyfield type tensor(d[2]) {",
                "      indexing: attribute",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    first-phase {",
                "      expression: sum(query(foo) + f() + sum(attribute(anyfield)))",
                "    }",
                "    function f() {",
                "      query(bar) + query(baz)",
                "    }",
                "  }",
                "}"
        ));
        builder.build(true);
        String message = logger.findMessage("The following query features");
        assertNull(message);
    }

    private static String elementwiseMatchesSchema(String feature) {
        return joinLines(
                "schema test {",
                "  document test { ",
                "    struct person {",
                "      field name type string {}",
                "      field age type int {}",
                "    }",
                "    field people type array<person> {",
                "      indexing: summary",
                "      struct-field name { indexing: attribute }",
                "      struct-field age { indexing: attribute }",
                "    }",
                "    field props type map<string, string> {",
                "      indexing: summary",
                "      struct-field key { indexing: attribute }",
                "      struct-field value { indexing: attribute }",
                "    }",
                "    field tags type array<string> {",
                "      indexing: attribute | summary",
                "    }",
                "    field title type string {",
                "      indexing: index | summary",
                "    }",
                "    field location type position {",
                "      indexing: attribute | summary",
                "    }",
                "    field locations type array<position> {",
                "      indexing: attribute | summary",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    function my_func() {",
                "      reduce(" + feature + ", sum)",
                "    }",
                "    first-phase {",
                "      expression: my_func",
                "    }",
                "    summary-features: " + feature,
                "  }",
                "}");
    }

    private static void buildElementwiseMatches(String feature) throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(elementwiseMatchesSchema(feature));
        builder.build(true);
    }

    private static void assertElementwiseMatchesFails(String feature, String fieldName) throws Exception {
        try {
            buildElementwiseMatches(feature);
            fail("Expected exception");
        }
        catch (IllegalArgumentException expected) {
            assertEquals("In schema 'test', rank profile 'my_rank_profile': The function 'my_func' is invalid: " +
                         feature + " is invalid: field '" + fieldName + "' is not an array of struct or map field",
                         Exceptions.toMessageString(expected));
        }
    }

    @Test
    void elementwiseMatchesIsAcceptedForArrayOfStructAndMapFields() throws Exception {
        buildElementwiseMatches("elementwise(matches(people),x,float)");
        buildElementwiseMatches("elementwise(matches(props),x)");
    }

    @Test
    void elementwiseMatchesIsRejectedForOtherFields() throws Exception {
        assertElementwiseMatchesFails("elementwise(matches(tags),x,float)", "tags");
        assertElementwiseMatchesFails("elementwise(matches(title),x,float)", "title");
        assertElementwiseMatchesFails("elementwise(matches(people.name),x,float)", "people.name");
        assertElementwiseMatchesFails("elementwise(matches(unknown),x,float)", "unknown");
        assertElementwiseMatchesFails("elementwise(matches(location),x,float)", "location");
        assertElementwiseMatchesFails("elementwise(matches(locations),x,float)", "locations");
    }

    @Test
    void elementwiseMatchesIsAcceptedForImportedArrayOfStructAndMapFields() throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "schema parent {",
                "  document parent {",
                "    struct person {",
                "      field name type string {}",
                "    }",
                "    field people type array<person> {",
                "      indexing: summary",
                "      struct-field name { indexing: attribute }",
                "    }",
                "    field props type map<string, string> {",
                "      indexing: summary",
                "      struct-field key { indexing: attribute }",
                "      struct-field value { indexing: attribute }",
                "    }",
                "  }",
                "}"));
        builder.addSchema(joinLines(
                "schema child {",
                "  document child {",
                "    field ref type reference<parent> {",
                "      indexing: attribute | summary",
                "    }",
                "  }",
                "  import field ref.people as imported_people {}",
                "  import field ref.props as imported_props {}",
                "  rank-profile my_rank_profile {",
                "    summary-features {",
                "      elementwise(matches(imported_people),x,float)",
                "      elementwise(matches(imported_props),x)",
                "    }",
                "  }",
                "}"));
        builder.build(true);
    }

    @Test
    void elementwiseMatchesIsValidatedInSummaryFeatures() throws Exception {
        try {
            ApplicationBuilder builder = new ApplicationBuilder();
            builder.addSchema(joinLines(
                    "schema test {",
                    "  document test { ",
                    "    field tags type array<string> {",
                    "      indexing: attribute | summary",
                    "    }",
                    "  }",
                    "  rank-profile my_rank_profile {",
                    "    summary-features: elementwise(matches(tags),x,float)",
                    "  }",
                    "}"));
            builder.build(true);
            fail("Expected exception");
        }
        catch (IllegalArgumentException expected) {
            String message = Exceptions.toMessageString(expected);
            assertTrue(message.contains("field 'tags' is not an array of struct or map field"), message);
        }
    }

    @Test
    void elementwiseBm25IsNotAffectedByElementwiseMatchesValidation() throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "schema test {",
                "  document test { ",
                "    field chunks type array<string> {",
                "      indexing: index | summary",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    summary-features: elementwise(bm25(chunks),x,float)",
                "  }",
                "}"));
        builder.build(true);
    }

    @Test
    void elementwiseDefaultCellTypeIsFloatForMatchesAndDoubleForBm25() throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "schema test {",
                "  document test { ",
                "    struct person {",
                "      field name type string {}",
                "    }",
                "    field people type array<person> {",
                "      indexing: summary",
                "      struct-field name { indexing: attribute }",
                "    }",
                "    field chunks type array<string> {",
                "      indexing: index | summary",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    summary-features {",
                "      elementwise(matches(people),x)",
                "      elementwise(matches(people),x,double)",
                "      elementwise(bm25(chunks),x)",
                "    }",
                "  }",
                "}"));
        builder.build(true);
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        var context = profile.typeContext(builder.getQueryProfileRegistry());
        assertEquals(TensorType.fromSpec("tensor<float>(x{})"),
                     summaryFeatures(profile).get("elementwise(matches(people),x)").type(context));
        assertEquals(TensorType.fromSpec("tensor(x{})"),
                     summaryFeatures(profile).get("elementwise(matches(people),x,double)").type(context));
        assertEquals(TensorType.fromSpec("tensor(x{})"),
                     summaryFeatures(profile).get("elementwise(bm25(chunks),x)").type(context));
    }

    @Test
    void constantNamedBm25ForLabelsIsResolvedAsConstant() throws Exception {
        // A bare identifier with the name of the bm25_for_labels feature is not that feature
        ApplicationBuilder builder = buildWithFirstPhase("reduce(bm25_for_labels, sum)",
                                                         "summary-features {",
                                                         "  bm25_for_labels",
                                                         "}",
                                                         "constants {",
                                                         "  bm25_for_labels tensor(y{}):{{y:bar}:2}",
                                                         "}");
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        assertEquals(TensorType.fromSpec("tensor(y{})"),
                     summaryFeatures(profile).get("bm25_for_labels").type(profile.typeContext(builder.getQueryProfileRegistry())));
    }

    @Test
    void constantNamedClosestIsResolvedAsConstant() throws Exception {
        // A bare identifier with the name of the closest feature is not that feature
        ApplicationBuilder builder = buildWithFirstPhase("reduce(closest, sum)",
                                                         "summary-features {",
                                                         "  closest",
                                                         "}",
                                                         "constants {",
                                                         "  closest tensor(y{}):{{y:bar}:2}",
                                                         "}");
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        assertEquals(TensorType.fromSpec("tensor(y{})"),
                     summaryFeatures(profile).get("closest").type(profile.typeContext(builder.getQueryProfileRegistry())));
    }

    private static ApplicationBuilder buildWithFirstPhase(String expression, String... profileLines) throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "schema test {",
                "  document test { ",
                "    field title type string {",
                "      indexing: index | summary",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    first-phase {",
                "      expression: " + expression,
                "    }",
                "    " + String.join("\n    ", profileLines),
                "  }",
                "}"));
        builder.build(true);
        return builder;
    }

    @Test
    void bareFeaturesRequiringArgumentsAreRejected() throws Exception {
        for (String name : List.of("bm25_for_labels", "closest", "elementwise", "labeled", "queryTermDocumentFrequency",
                                   "tensorFromLabels", "tensorFromLabelsWithOffset", "tensorFromStructs",
                                   "tensorFromWeightedSet")) {
            try {
                buildWithFirstPhase("reduce(" + name + ", sum)");
                fail("Expected exception for a bare " + name);
            }
            catch (IllegalArgumentException expected) {
                String message = Exceptions.toMessageString(expected);
                assertTrue(message.endsWith(": " + name + " is invalid: " +
                                            "not a constant, input or function, and as a feature it must have arguments"),
                           message);
            }
        }
    }

    @Test
    void functionsNamedAsLabelFeaturesShadowTheFeatures() throws Exception {
        // with no constant, a function with the name is used, also when called without parentheses
        for (String name : List.of("bm25_for_labels", "labeled")) {
            ApplicationBuilder builder = buildWithFirstPhase("reduce(" + name + " + " + name + "(), sum)",
                                                             "function " + name + "() {",
                                                             "  expression: tensor(z{}):{{z:a}:1}",
                                                             "}",
                                                             "summary-features {",
                                                             "  " + name,
                                                             "  " + name + "()",
                                                             "}");
            RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
            var context = profile.typeContext(builder.getQueryProfileRegistry());
            // name and name() are both written as name, so they can't be told apart by toString()
            var features = profile.getSummaryFeatures();
            assertEquals(2, features.size(), name);
            for (var feature : features)
                assertEquals(TensorType.fromSpec("tensor(z{})"), feature.type(context), feature.toString());
        }
    }

    @Test
    void typedFunctionArgumentsNamedAsLabelFeaturesGetTheirTypes() throws Exception {
        // Typed function arguments come from imported models, so add such a function directly
        for (String name : List.of("bm25_for_labels", "labeled")) {
            ApplicationBuilder builder = buildWithFirstPhase("1");
            RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
            var body = new RankingExpression("reduce(" + name + ", sum, x)");
            profile.addFunction(new ExpressionFunction("f", List.of(), body).withArgument(name, TensorType.fromSpec("tensor(x{},y{})")),
                                false);
            new RankingExpressionTypeResolver(builder.getSchema(), new BaseDeployLogger(), builder.getRankProfileRegistry(),
                                              new QueryProfiles()).process(true, false);
            assertEquals(TensorType.fromSpec("tensor(y{})"), profile.getFunctions().get("f").function().returnType().get(), name);
        }
    }

    private static ApplicationBuilder buildLabeled(String... features) throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "schema test {",
                "  document test { ",
                "    field title type string {",
                "      indexing: index | summary",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    summary-features {",
                "      " + String.join("\n      ", features),
                "    }",
                "  }",
                "}"));
        builder.build(true);
        return builder;
    }

    private static String labeledFailureMessage(String feature) throws Exception {
        try {
            buildLabeled(feature);
            fail("Expected exception for " + feature);
            return null;
        }
        catch (IllegalArgumentException expected) {
            return Exceptions.toMessageString(expected);
        }
    }

    private static void assertLabeledFails(String expectedMessage, String feature) throws Exception {
        String message = labeledFailureMessage(feature);
        assertTrue(message.endsWith(expectedMessage), "'" + message + "' should end with '" + expectedMessage + "'");
    }

    private static void assertLabeledFailsContaining(String expectedMessagePart, String feature) throws Exception {
        String message = labeledFailureMessage(feature);
        assertTrue(message.contains(expectedMessagePart), "'" + message + "' should contain '" + expectedMessagePart + "'");
    }

    @Test
    void labeledHasTypeGivenByItsArguments() throws Exception {
        ApplicationBuilder builder = buildLabeled("labeled(item, label: l)",
                                                  "labeled(bm25, label: l, field: title)",
                                                  "labeled(bm25, fields: f, elements: e, label.1: c, label.2: v, celltype: double)",
                                                  "labeled(item, label.4: d, label.3: c, label.2: b, label.1: a, celltype: int8)",
                                                  "labeled(item, label: l, celltype: bfloat16)",
                                                  "labeled(item, field: \"-\", label: l)",
                                                  "labeled(item, \" label : m \")",
                                                  "labeled(item, label: o).out");
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        var context = profile.typeContext(builder.getQueryProfileRegistry());
        var features = summaryFeatures(profile);
        assertEquals(TensorType.fromSpec("tensor<float>(l{})"),
                     features.get("labeled(item,\"label:l\")").type(context));
        assertEquals(TensorType.fromSpec("tensor<float>(l{})"),
                     features.get("labeled(bm25,\"label:l\",\"field:title\")").type(context));
        assertEquals(TensorType.fromSpec("tensor(c{},e{},f{},v{})"),
                     features.get("labeled(bm25,\"fields:f\",\"elements:e\",\"label.1:c\",\"label.2:v\",\"celltype:double\")").type(context));
        assertEquals(TensorType.fromSpec("tensor<int8>(a{},b{},c{},d{})"),
                     features.get("labeled(item,\"label.4:d\",\"label.3:c\",\"label.2:b\",\"label.1:a\",\"celltype:int8\")").type(context));
        assertEquals(TensorType.fromSpec("tensor<bfloat16>(l{})"),
                     features.get("labeled(item,\"label:l\",\"celltype:bfloat16\")").type(context));
        assertEquals(TensorType.fromSpec("tensor<float>(l{})"),
                     features.get("labeled(item,\"field:-\",\"label:l\")").type(context));
        // whitespace around the name and value of a quoted named argument is removed
        assertEquals(TensorType.fromSpec("tensor<float>(m{})"),
                     features.get("labeled(item,\" label : m \")").type(context));
        // the default output may be named
        assertEquals(TensorType.fromSpec("tensor<float>(o{})"),
                     features.get("labeled(item,\"label:o\").out").type(context));
    }

    @Test
    void labeledWithInvalidArgumentsIsRejected() throws Exception {
        assertLabeledFails("labeled must have the variant ('bm25' or 'item') as its first argument",
                           "labeled()");
        assertLabeledFails("The first argument of labeled(matches,\"label:l\") must be 'bm25' or 'item', not 'matches'",
                           "labeled(matches, label: l)");
        // the variant must be given without quotes
        assertLabeledFails("The first argument of labeled(\"bm25\",\"label:l\") must be 'bm25' or 'item' without quotes, not \"bm25\"",
                           "labeled(\"bm25\", label: l)");
        assertLabeledFails("The first argument of labeled(\"item\",\"label:l\") must be 'bm25' or 'item' without quotes, not \"item\"",
                           "labeled(\"item\", label: l)");
        // the only output is 'out'
        assertLabeledFails("labeled(item,\"label:l\").foo has no output 'foo': the only output of labeled is 'out'",
                           "labeled(item, label: l).foo");
        // a named first argument is not a quoted variant
        assertLabeledFails("The first argument of labeled(\"variant:bm25\",\"label:l\") must be 'bm25' or 'item', not '\"variant:bm25\"'",
                           "labeled(variant: bm25, label: l)");
        assertLabeledFails("labeled(item) must have one of the arguments 'label' or 'label.1'",
                           "labeled(item)");
        assertLabeledFails("labeled(item,\"fields:f\") must have one of the arguments 'label' or 'label.1'",
                           "labeled(item, fields: f)");
        assertLabeledFails("Arguments 'label' and 'label.N' of labeled(item,\"label:l\",\"label.1:a\") cannot be combined",
                           "labeled(item, label: l, label.1: a)");
        assertLabeledFails("Argument 'label.2' of labeled(item,\"label.2:b\") requires 'label.1'",
                           "labeled(item, label.2: b)");
        assertLabeledFails("Argument 'label.3' of labeled(item,\"label.1:a\",\"label.3:c\") requires 'label.2'",
                           "labeled(item, label.1: a, label.3: c)");
        assertLabeledFails("Argument 'label.4' of labeled(item,\"label.1:a\",\"label.2:b\",\"label.4:d\") requires 'label.3'",
                           "labeled(item, label.1: a, label.2: b, label.4: d)");
        assertLabeledFails("Arguments 'label' and 'label.N' of labeled(item,\"label.2:b\",\"label:l\",\"label.1:a\") cannot be combined",
                           "labeled(item, label.2: b, label: l, label.1: a)");
        assertLabeledFails("Unknown argument 'label.5' of labeled(item,\"label.5:a\")",
                           "labeled(item, label.5: a)");
        assertLabeledFails("Unknown argument 'label.0' of labeled(item,\"label.0:a\")",
                           "labeled(item, label.0: a)");
        assertLabeledFails("Unknown argument 'label.12' of labeled(item,\"label.12:a\")",
                           "labeled(item, label.12: a)");
        assertLabeledFails("Unknown argument 'foo' of labeled(item,\"label:l\",\"foo:bar\")",
                           "labeled(item, label: l, foo: bar)");
        assertLabeledFails("Argument 'label' of labeled(item,\"label:l\",\"label:m\") is given more than once",
                           "labeled(item, label: l, label: m)");
        assertLabeledFails("Dimension name 'l' is used more than once in labeled(item,\"label:l\",\"fields:l\")",
                           "labeled(item, label: l, fields: l)");
        assertLabeledFails("The 'bm25' variant of labeled(bm25,\"field:-\",\"label:l\") has no scores for field '-' (the labeled() query item wrappers)",
                           "labeled(bm25, field: \"-\", label: l)");
        assertLabeledFails("Argument 'celltype' of labeled(item,\"label:l\",\"celltype:complex\") is invalid: " +
                           "Value type must be either 'double', 'float', 'bfloat16', or 'int8' but was 'complex'",
                           "labeled(item, label: l, celltype: complex)");
        // a string without a colon
        assertLabeledFails("Argument 2 of labeled(item,\"label\") must be of the form name: value, not \"label\"",
                           "labeled(item, \"label\")");
        // not a constant
        assertLabeledFails("Argument 3 of labeled(item,\"label:l\",title) must be of the form name: value, not title",
                           "labeled(item, label: l, title)");
        // no name or no value
        assertLabeledFails("Argument 2 of labeled(item,\":l\") must be of the form name: value, not \":l\"",
                           "labeled(item, \":l\")");
        assertLabeledFails("Argument 2 of labeled(item,\"label:\") must be of the form name: value, not \"label:\"",
                           "labeled(item, \"label:\")");
        // the rest of the message comes from TensorType
        assertLabeledFailsContaining("Invalid dimension name 'a b' in labeled(item,\"label:a b\")",
                                     "labeled(item, \"label:a b\")");
    }

    @Test
    void constantNamedLabeledIsResolvedAsConstant() throws Exception {
        // A bare identifier with the name of the labeled feature is not that feature
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "schema test {",
                "  document test { ",
                "    field title type string {",
                "      indexing: index | summary",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    first-phase {",
                "      expression: reduce(labeled, sum)",
                "    }",
                "    summary-features {",
                "      labeled",
                "    }",
                "    constants {",
                "      labeled tensor(y{}):{{y:bar}:2}",
                "    }",
                "  }",
                "}"));
        builder.build(true);
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        assertEquals(TensorType.fromSpec("tensor(y{})"),
                     summaryFeatures(profile).get("labeled").type(profile.typeContext(builder.getQueryProfileRegistry())));
    }

    @Test
    void labelFeaturesOnlyHaveTheirOwnOutput() throws Exception {
        // the only output of bm25_for_labels is 'score', and of matches_for_labels 'out'
        ApplicationBuilder builder = buildWithFirstPhase("1",
                                                         "summary-features {",
                                                         "  bm25_for_labels(title).score",
                                                         "  matches_for_labels(title).out",
                                                         "}");
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        var context = profile.typeContext(builder.getQueryProfileRegistry());
        var features = summaryFeatures(profile);
        assertEquals(TensorType.fromSpec("tensor<float>(label{})"), features.get("bm25_for_labels(title).score").type(context));
        assertEquals(TensorType.fromSpec("tensor<float>(label{})"), features.get("matches_for_labels(title).out").type(context));

        assertWrongOutputFails("bm25_for_labels(title).out",
                               "bm25_for_labels(title).out has no output 'out': the only output of bm25_for_labels is 'score'");
        assertWrongOutputFails("matches_for_labels(title).score",
                               "matches_for_labels(title).score has no output 'score': the only output of matches_for_labels is 'out'");
    }

    private static void assertWrongOutputFails(String feature, String expectedMessageEnd) throws Exception {
        try {
            buildWithFirstPhase("1", "summary-features {", "  " + feature, "}");
            fail("Expected exception for " + feature);
        }
        catch (IllegalArgumentException expected) {
            String message = Exceptions.toMessageString(expected);
            assertTrue(message.endsWith(expectedMessageEnd), "'" + message + "' should end with '" + expectedMessageEnd + "'");
        }
    }

    @Test
    void tensorFromStructsHasTypeGivenByItsArguments() throws Exception {
        ApplicationBuilder builder = buildTensorFromStructs("tensorFromStructs(attribute(items), name, price, float)",
                                                            "tensorFromStructs(attribute(ids), id, score, double)",
                                                            "tensorFromStructs(attribute(items), name, region, price, float)");
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        var context = profile.typeContext(builder.getQueryProfileRegistry());
        var features = summaryFeatures(profile);
        assertEquals(TensorType.fromSpec("tensor<float>(name{})"),
                     features.get("tensorFromStructs(attribute(items),name,price,float)").type(context));
        assertEquals(TensorType.fromSpec("tensor(id{})"),
                     features.get("tensorFromStructs(attribute(ids),id,score,double)").type(context));
        assertEquals(TensorType.fromSpec("tensor<float>(name{},region{})"),
                     features.get("tensorFromStructs(attribute(items),name,region,price,float)").type(context));
    }

    @Test
    void tensorFromStructsWithInvalidArgumentsIsRejected() {
        assertTensorFromStructsFails("tensorFromStructs(attribute(items),name,float) should have 4-8 arguments, not 3: " +
                                     "(attribute(myarray), mykeyfield1[, ...[, mykeyfield5]], myvaluefield, celltype)",
                                     "tensorFromStructs(attribute(items), name, float)");
        assertTensorFromStructsFails("Bad first argument of tensorFromStructs must be an attribute feature, not items",
                                     "tensorFromStructs(items, name, price, float)");
    }

    private static ApplicationBuilder buildTensorFromStructs(String... features) throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "schema test {",
                "  document test { ",
                "    struct item {",
                "      field name type string {}",
                "      field region type string {}",
                "      field price type float {}",
                "    }",
                "    struct entry {",
                "      field id type int {}",
                "      field score type double {}",
                "    }",
                "    field items type array<item> {",
                "      indexing: summary",
                "      struct-field name { indexing: attribute }",
                "      struct-field region { indexing: attribute }",
                "      struct-field price { indexing: attribute }",
                "    }",
                "    field ids type array<entry> {",
                "      indexing: summary",
                "      struct-field id { indexing: attribute }",
                "      struct-field score { indexing: attribute }",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    summary-features {",
                "      " + String.join("\n      ", features),
                "    }",
                "  }",
                "}"));
        builder.build(true);
        return builder;
    }

    private static void assertTensorFromStructsFails(String expectedMessageEnd, String feature) {
        var e = assertThrows(IllegalArgumentException.class, () -> buildTensorFromStructs(feature), feature);
        String message = Exceptions.toMessageString(e);
        assertTrue(message.endsWith(expectedMessageEnd), "'" + message + "' should end with '" + expectedMessageEnd + "'");
    }

    @Test
    void tensorFromLabelsAndWeightedSetHaveTypeGivenByTheirArguments() throws Exception {
        var features = resolveTensorFeatureTypes("tensorFromLabels(attribute(tags))",
                                                 "tensorFromLabels(attribute(tags), tag)",
                                                 "tensorFromWeightedSet(attribute(weights))",
                                                 "tensorFromWeightedSet(attribute(weights), key)");
        assertEquals(TensorType.fromSpec("tensor(tags{})"), features.get("tensorFromLabels(attribute(tags))"));
        assertEquals(TensorType.fromSpec("tensor(tag{})"), features.get("tensorFromLabels(attribute(tags),tag)"));
        assertEquals(TensorType.fromSpec("tensor(weights{})"), features.get("tensorFromWeightedSet(attribute(weights))"));
        assertEquals(TensorType.fromSpec("tensor(key{})"), features.get("tensorFromWeightedSet(attribute(weights),key)"));
    }

    @Test
    void tensorFromLabelsAndWeightedSetWithInvalidArgumentsAreRejected() {
        assertTensorFeatureFails("The first argument of tensorFromLabels must be a simple feature, not tags",
                                 "tensorFromLabels(tags)");
        assertTensorFeatureFails("The second argument of tensorFromLabels must be a dimension name, not 1",
                                 "tensorFromLabels(attribute(tags), 1)");
        assertTensorFeatureFails("The first argument of tensorFromWeightedSet must be a simple feature, not weights",
                                 "tensorFromWeightedSet(weights)");
        assertTensorFeatureFails("The second argument of tensorFromWeightedSet must be a dimension name, not 1",
                                 "tensorFromWeightedSet(attribute(weights), 1)");
    }

    @Test
    void tensorFromLabelsWithOffsetHasTypeGivenByItsArguments() throws Exception {
        var features = resolveTensorFeatureTypes("tensorFromLabelsWithOffset(attribute(tags), label, offset)");
        assertEquals(TensorType.fromSpec("tensor<float>(label{},offset{})"),
                     features.get("tensorFromLabelsWithOffset(attribute(tags),label,offset)"));
    }

    @Test
    void tensorFromLabelsWithOffsetWithInvalidArgumentsIsRejected() {
        assertTensorFeatureFails("tensorFromLabelsWithOffset(attribute(tags),label) must have 3 arguments, not 2: " +
                                 "(attribute(myarray), label-dimension, offset-dimension)",
                                 "tensorFromLabelsWithOffset(attribute(tags), label)");
        assertTensorFeatureFails("The first argument of tensorFromLabelsWithOffset must be a simple feature, not tags",
                                 "tensorFromLabelsWithOffset(tags, label, offset)");
        assertTensorFeatureFails("The second argument of tensorFromLabelsWithOffset must be a dimension name, not 1",
                                 "tensorFromLabelsWithOffset(attribute(tags), 1, offset)");
        assertTensorFeatureFails("The third argument of tensorFromLabelsWithOffset must be a dimension name, not 1",
                                 "tensorFromLabelsWithOffset(attribute(tags), label, 1)");
    }

    @Test
    void closestHasTheMappedSubtypeOfItsAttribute() throws Exception {
        var features = resolveTensorFeatureTypes("closest(embeddings)", "closest(embeddings, my_nn)");
        assertEquals(TensorType.fromSpec("tensor<float>(doc{})"), features.get("closest(embeddings)"));
        assertEquals(TensorType.fromSpec("tensor<float>(doc{})"), features.get("closest(embeddings,my_nn)"));
    }

    @Test
    void closestWithInvalidArgumentsIsRejected() {
        assertTensorFeatureFails("closest must have one or two arguments",
                                 "closest(embeddings, my_nn, extra)");
        assertTensorFeatureFails("The first argument of closest must be the name of a tensor attribute, not attribute(embeddings)",
                                 "closest(attribute(embeddings))");
        assertTensorFeatureFails("The first argument of closest must be the name of a tensor attribute, not tags",
                                 "closest(tags)");
        assertTensorFeatureFails("Unexpected tensor type tensor<float>(x[4]) for attribute(vector) used by closest(vector)",
                                 "closest(vector)");
    }

    @Test
    void elementwiseHasTypeGivenByItsArguments() throws Exception {
        var features = resolveTensorFeatureTypes("elementwise(bm25(chunks), x, int8)");
        assertEquals(TensorType.fromSpec("tensor<int8>(x{})"), features.get("elementwise(bm25(chunks),x,int8)"));
    }

    @Test
    void elementwiseWithInvalidArgumentsIsRejected() {
        assertTensorFeatureFails("elementwise(bm25(chunks)) must have two or three arguments",
                                 "elementwise(bm25(chunks))");
        assertTensorFeatureFails("The second argument of elementwise must be a dimension name, not 1",
                                 "elementwise(bm25(chunks), 1)");
    }

    @Test
    void bareMatchesForLabelsIsTheFeature() throws Exception {
        // matches_for_labels may have no arguments, so unlike bm25_for_labels and labeled, a bare identifier is the feature
        var features = resolveTensorFeatureTypes("matches_for_labels");
        assertEquals(TensorType.fromSpec("tensor<float>(label{})"), features.get("matches_for_labels"));
    }

    private static Map<String, TensorType> resolveTensorFeatureTypes(String... features) throws Exception {
        ApplicationBuilder builder = buildTensorFeatures(features);
        RankProfile profile = builder.getRankProfileRegistry().get(builder.getSchema(), "my_rank_profile");
        var context = profile.typeContext(builder.getQueryProfileRegistry());
        return profile.getSummaryFeatures().stream().collect(Collectors.toMap(f -> f.toString(), f -> f.type(context)));
    }

    private static ApplicationBuilder buildTensorFeatures(String... features) throws Exception {
        ApplicationBuilder builder = new ApplicationBuilder();
        builder.addSchema(joinLines(
                "schema test {",
                "  document test { ",
                "    field tags type array<string> {",
                "      indexing: attribute",
                "    }",
                "    field weights type weightedset<string> {",
                "      indexing: attribute",
                "    }",
                "    field embeddings type tensor<float>(doc{},x[4]) {",
                "      indexing: attribute",
                "    }",
                "    field vector type tensor<float>(x[4]) {",
                "      indexing: attribute",
                "    }",
                "    field chunks type array<string> {",
                "      indexing: index",
                "    }",
                "  }",
                "  rank-profile my_rank_profile {",
                "    summary-features {",
                "      " + String.join("\n      ", features),
                "    }",
                "  }",
                "}"));
        builder.build(true);
        return builder;
    }

    private static void assertTensorFeatureFails(String expectedMessageEnd, String feature) {
        var e = assertThrows(IllegalArgumentException.class, () -> buildTensorFeatures(feature), feature);
        String message = Exceptions.toMessageString(e);
        assertTrue(message.endsWith(expectedMessageEnd), "'" + message + "' should end with '" + expectedMessageEnd + "'");
    }

    private Map<String, ReferenceNode> summaryFeatures(RankProfile profile) {
        return profile.getSummaryFeatures().stream().collect(Collectors.toMap(f -> f.toString(), f -> f));
    }

    private static class InspectableDeployLogger implements DeployLogger {

        private final List<String> messages = new ArrayList<>();

        @Override
        public void log(Level level, String message) {
            messages.add(level + ": " + message);
        }

        /** Returns the first message containing the given string, or null if none */
        public String findMessage(String substring) {
            return messages.stream().filter(message -> message.contains(substring)).findFirst().orElse(null);
        }

    }

}
