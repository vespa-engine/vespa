// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/searchlib/common/geo_location_spec.h>
#include <vespa/searchlib/features/bm25_utils.h>
#include <vespa/searchlib/features/labeled_blueprint.h>
#include <vespa/searchlib/features/setup.h>
#include <vespa/searchlib/fef/fef.h>
#include <vespa/searchlib/fef/objectstore.h>
#include <vespa/searchlib/fef/test/dummy_dependency_handler.h>
#include <vespa/searchlib/fef/test/ftlib.h>
#include <vespa/searchlib/fef/test/indexenvironment.h>
#include <vespa/searchlib/fef/test/indexenvironmentbuilder.h>
#include <vespa/searchlib/fef/test/labels.h>
#include <vespa/searchlib/fef/test/queryenvironment.h>
#include <vespa/vespalib/gtest/gtest.h>

using namespace search::fef;
using namespace search::fef::test;
using namespace search::features;
using search::common::GeoLocation;
using search::common::GeoLocationSpec;
using search::fef::objectstore::as_value;
using vespalib::eval::spec_from_value;
using vespalib::eval::TensorSpec;
using CollectionType = FieldInfo::CollectionType;
using StringVector = std::vector<std::string>;

namespace {

std::string join(const StringVector& params) {
    std::string result;
    for (const auto& param : params) {
        result += (result.empty() ? "" : " | ") + param;
    }
    return result;
}

struct LabeledBlueprintTest : ::testing::Test {
    IndexEnvironment index_env;

    LabeledBlueprintTest() : index_env() {
        IndexEnvironmentBuilder builder(index_env);
        builder.addField(FieldType::INDEX, CollectionType::SINGLE, "foo");
        builder.addField(FieldType::INDEX, CollectionType::ARRAY, "bar");
        builder.addField(FieldType::ATTRIBUTE, CollectionType::SINGLE, "tags");
        builder.addField(FieldType::INDEX, CollectionType::SINGLE, "baz");
    }
    ~LabeledBlueprintTest() override;

    std::string setup_fail(const StringVector& params) {
        SCOPED_TRACE(join(params));
        LabeledBlueprint       bp;
        DummyDependencyHandler deps(bp);
        bp.setName("labeled");
        EXPECT_FALSE(((Blueprint&)bp).setup(index_env, params));
        return deps.fail_msg;
    }
    std::string setup_type(const StringVector& params) {
        SCOPED_TRACE(join(params));
        LabeledBlueprint       bp;
        DummyDependencyHandler deps(bp);
        bp.setName("labeled");
        EXPECT_TRUE(((Blueprint&)bp).setup(index_env, params)) << deps.fail_msg;
        EXPECT_EQ(0u, deps.input.size());
        EXPECT_EQ(StringVector{"out"}, deps.output);
        if (deps.output_type.size() != 1 || !deps.output_type[0].is_object()) {
            return "not an object";
        }
        return deps.output_type[0].type().to_spec();
    }
};

LabeledBlueprintTest::~LabeledBlueprintTest() = default;

TEST_F(LabeledBlueprintTest, setup_fails_for_invalid_parameter_lists) {
    EXPECT_EQ("The first parameter must be 'bm25' or 'item', but was 'matches'", setup_fail({"matches", "label:l"}));
    EXPECT_EQ("One of the parameters 'label' or 'label.1' is required", setup_fail({"item"}));
    EXPECT_EQ("One of the parameters 'label' or 'label.1' is required", setup_fail({"item", "fields:f"}));
    EXPECT_EQ("Parameters 'label' and 'label.N' cannot be combined", setup_fail({"item", "label:l", "label.1:a"}));
    EXPECT_EQ("Parameter 'label.2' requires 'label.1'", setup_fail({"item", "label.2:b"}));
    EXPECT_EQ("Parameter 'label.3' requires 'label.2'", setup_fail({"item", "label.1:a", "label.3:c"}));
    EXPECT_EQ("Unknown parameter 'label.5'", setup_fail({"item", "label.5:a"}));
    EXPECT_EQ("Unknown parameter 'label.0'", setup_fail({"item", "label.0:a"}));
    EXPECT_EQ("Unknown parameter 'foo'", setup_fail({"item", "label:l", "foo:bar"}));
    EXPECT_EQ("Parameter 'label' must be of the form name:value", setup_fail({"item", "label"}));
    EXPECT_EQ("Parameter 'label:' must be of the form name:value", setup_fail({"item", "label:"}));
    EXPECT_EQ("Parameter 'label' is given more than once", setup_fail({"item", "label:l", "label:m"}));
    EXPECT_EQ("Dimension name 'l' is used more than once", setup_fail({"item", "label:l", "fields:l"}));
    EXPECT_EQ("'complex' is not a valid tensor cell type", setup_fail({"item", "label:l", "celltype:complex"}));
    EXPECT_EQ("Unknown field 'unknown'", setup_fail({"item", "label:l", "field:unknown"}));
    EXPECT_EQ("Field 'tags' is not an index field", setup_fail({"bm25", "label:l", "field:tags"}));
    EXPECT_EQ("The 'bm25' variant has no scores for field '-' (the labeled() query item wrappers)",
              setup_fail({"bm25", "label:l", "field:-"}));
    EXPECT_EQ("Invalid tensor dimension name(s) for the output tensor", setup_fail({"item", "label:1x"}));
}

TEST_F(LabeledBlueprintTest, setup_gives_output_type) {
    EXPECT_EQ("tensor<float>(l{})", setup_type({"item", "label:l"}));
    EXPECT_EQ("tensor<float>(l{})", setup_type({"bm25", "label:l"}));
    EXPECT_EQ("tensor<float>(l{})", setup_type({"item", "label:l", "field:tags"}));
    EXPECT_EQ("tensor<float>(l{})", setup_type({"bm25", "label:l", "field:foo"}));
    EXPECT_EQ("tensor<float>(l{})", setup_type({"item", "label:l", "field:-"}));
    EXPECT_EQ("tensor(clause{},elem{},field{},variant{})",
              setup_type({"bm25", " fields : field ", "elements: elem", "label.1: clause", "label.2: variant",
                          "celltype: double"}));
    EXPECT_EQ("tensor<int8>(a{},b{},c{},d{})",
              setup_type({"item", "label.4:d", "label.3:c", "label.2:b", "label.1:a", "celltype:int8"}));
}

TEST_F(LabeledBlueprintTest, bm25_shares_average_lengths_with_bm25) {
    for (bool elementwise : {false, true}) {
        LabeledBlueprint       bp;
        DummyDependencyHandler deps(bp);
        bp.setName("labeled");
        StringVector params{"bm25", "label:l"};
        if (elementwise) {
            params.emplace_back("elements:e");
        }
        ASSERT_TRUE(((Blueprint&)bp).setup(index_env, params));
        QueryEnvironment query_env(&index_env);
        query_env.get_field_length_info_map()["foo"] = search::index::FieldLengthInfo(10.0, 4.0, 1);
        query_env.get_field_length_info_map()["bar"] = search::index::FieldLengthInfo(20.0, 5.0, 1);
        query_env.get_field_length_info_map()["baz"] = search::index::FieldLengthInfo(30.0, 6.0, 1);
        // the query searches foo, bar and tags, but not baz
        for (const char* name : {"foo", "bar", "tags", "foo"}) {
            SimpleTermData term;
            term.addField(index_env.getFieldByName(name)->id());
            query_env.getTerms().push_back(term);
        }
        ObjectStore store;
        bp.prepareSharedState(query_env, store);
        if (elementwise) {
            EXPECT_DOUBLE_EQ(4.0, as_value<double>(*store.get("bm25.ael.foo")));
            EXPECT_DOUBLE_EQ(5.0, as_value<double>(*store.get("bm25.ael.bar")));
        } else {
            EXPECT_DOUBLE_EQ(10.0, as_value<double>(*store.get("bm25.afl.foo")));
            EXPECT_DOUBLE_EQ(20.0, as_value<double>(*store.get("bm25.afl.bar")));
        }
        // not an index field
        EXPECT_EQ(nullptr, store.get("bm25.afl.tags"));
        EXPECT_EQ(nullptr, store.get("bm25.ael.tags"));
        // not searched by the query
        EXPECT_EQ(nullptr, store.get("bm25.afl.baz"));
        EXPECT_EQ(nullptr, store.get("bm25.ael.baz"));
    }
}

constexpr uint32_t total_doc_count = 100;

/**
 * Query terms:
 *   0: uid 11, field foo
 *   1: uid 12, field bar
 *   2: uid 13, fields foo and bar
 *   3: uid 14, field tags (attribute)
 *   4: uid 15, the "no field", like a labeled() query item wrapper
 */
struct LabeledFixture {
    BlueprintFactory           factory;
    FtFeatureTest              test;
    test::MatchDataBuilder::UP match_data;

    explicit LabeledFixture(const std::string& feature) : factory(), test(factory, feature), match_data() {
        setup_search_features(factory);
        auto& index_builder = test.getIndexEnv().getBuilder();
        index_builder.addField(FieldType::INDEX, CollectionType::SINGLE, "foo");
        index_builder.addField(FieldType::INDEX, CollectionType::ARRAY, "bar");
        index_builder.addField(FieldType::ATTRIBUTE, CollectionType::SINGLE, "tags");
        // the zcurve attribute of the position field "pos"
        index_builder.addField(FieldType::ATTRIBUTE, CollectionType::SINGLE, "pos_zcurve");
        // an ordinary attribute with a name like a zcurve attribute
        index_builder.addField(FieldType::ATTRIBUTE, CollectionType::SINGLE, "manual_zcurve");
        index_builder.addField(FieldType::ATTRIBUTE, CollectionType::WEIGHTEDSET, "wset");
        // an array of struct field, searched by sameElement
        index_builder.addField(FieldType::VIRTUAL, CollectionType::ARRAY, "structs");
        auto& builder = test.getQueryEnv().getBuilder();
        auto* t0 = builder.addIndexNode({"foo"});
        t0->setUniqueId(11);
        t0->field(0).setDocFreq(25, total_doc_count);
        auto* t1 = builder.addIndexNode({"bar"});
        t1->setUniqueId(12);
        t1->field(0).setDocFreq(35, total_doc_count);
        auto* t2 = builder.addIndexNode({"foo", "bar"});
        t2->setUniqueId(13);
        t2->field(0).setDocFreq(45, total_doc_count);
        t2->field(1).setDocFreq(55, total_doc_count);
        auto* t3 = builder.addAttributeNode("tags");
        t3->setUniqueId(14);
        auto& query_env = test.getQueryEnv();
        query_env.getTerms().push_back(SimpleTermData());
        SimpleTermData& t4 = query_env.getTerms().back();
        t4.setUniqueId(15);
        auto& t4_field = t4.addField(FieldInfo::no_field().id());
        t4_field.setHandle(query_env.getLayout().allocTermField(t4_field.getFieldId()));
        builder.set_avg_field_length("foo", 10);
        builder.set_avg_field_length("bar", 5);
    }
    ~LabeledFixture();

    void add_label(const std::string& label, const std::vector<uint32_t>& uids) {
        MultiLabel(label, uids).inject(test.getQueryEnv().getProperties());
    }
    void setup() {
        ASSERT_TRUE(test.setup());
        match_data = test.createMatchDataBuilder();
        for (auto [term_id, field_id] :
             std::vector<std::pair<uint32_t, uint32_t>>{{0, 1}, {1, 2}, {2, 1}, {2, 2}, {3, 3}, {4, 0}})
        {
            tfmd(term_id, field_id)->reset(123);
        }
    }
    TermFieldMatchData* tfmd(uint32_t term_id, uint32_t field_id) {
        auto* result = match_data->getTermFieldMatchData(term_id, field_id);
        EXPECT_TRUE(result != nullptr);
        return result;
    }
    // a match without positions, with the given interleaved features
    void match(uint32_t term_id, uint32_t field_id, uint16_t num_occs = 1, uint16_t field_length = 1) {
        auto* md = tfmd(term_id, field_id);
        md->reset(1);
        md->setNumOccs(num_occs);
        md->setFieldLength(field_length);
    }
    // a match with positions: (element id, element length) per occurrence
    void match_positions(uint32_t term_id, uint32_t field_id,
                         const std::vector<std::pair<uint32_t, uint32_t>>& occurrences) {
        auto* md = tfmd(term_id, field_id);
        md->reset(1);
        uint32_t pos = 0;
        for (auto [element_id, element_length] : occurrences) {
            md->appendPosition(TermFieldMatchDataPosition(element_id, pos++, 1, element_length));
        }
    }
    void match_wrapper(double score) { tfmd(4, 0)->setRawScore(1, score); }
    // a match with a raw score instead of positions, like nearestNeighbor or sparseTensorWand
    void match_raw(uint32_t term_id, uint32_t field_id, double score) {
        tfmd(term_id, field_id)->setRawScore(1, score);
    }
    TensorSpec execute() { return spec_from_value(test.resolveObjectFeature(1)); }
    uint32_t field_id(const std::string& name) { return test.getIndexEnv().getFieldByName(name)->id(); }
};

LabeledFixture::~LabeledFixture() = default;

TEST(LabeledItemTest, matching_label_gives_one) {
    LabeledFixture f(R"(labeled(item,"label:l"))");
    f.add_label("x", {11});
    f.add_label("y", {12});
    f.setup();
    f.match(0, 1);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", "x"}}, 1), f.execute());
}

TEST(LabeledItemTest, label_matching_several_terms_and_fields_still_gives_one) {
    LabeledFixture f(R"(labeled(item,"label:l"))");
    f.add_label("x", {11, 13});
    f.setup();
    f.match(0, 1);
    f.match(2, 1);
    f.match(2, 2);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", "x"}}, 1), f.execute());
}

TEST(LabeledItemTest, attribute_match_gives_one) {
    LabeledFixture f(R"(labeled(item,"label:l"))");
    f.add_label("x", {14});
    f.setup();
    f.match(3, 3);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", "x"}}, 1), f.execute());
}

TEST(LabeledItemTest, labeled_wrapper_gives_its_score) {
    LabeledFixture f(R"(labeled(item,"label:l"))");
    f.add_label("w", {15});
    f.add_label("x", {11});
    f.setup();
    f.match(0, 1);
    f.match_wrapper(2.5);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", "w"}}, 2.5).add({{"l", "x"}}, 1), f.execute());
}

TEST(LabeledItemTest, raw_score_is_the_value_of_items_setting_one) {
    for (double score : {0.25, 0.0, -2.0}) {
        SCOPED_TRACE(score);
        LabeledFixture f(R"(labeled(item,"label:l","celltype:double"))");
        f.add_label("x", {14});
        f.add_label("y", {11});
        f.setup();
        f.match_raw(3, 3, score); // a raw score of zero (or below) is still a match with that score
        f.match(0, 1);
        EXPECT_EQ(TensorSpec("tensor(l{})").add({{"l", "x"}}, score).add({{"l", "y"}}, 1), f.execute());
    }
}

TEST(LabeledItemTest, raw_score_is_in_element_zero_of_its_field) {
    LabeledFixture f(R"(labeled(item,"label:l","fields:f","elements:e"))");
    f.add_label("x", {14});
    f.setup();
    f.match_raw(3, 3, 0.75);
    EXPECT_EQ(TensorSpec("tensor<float>(e{},f{},l{})").add({{"e", "0"}, {"f", "tags"}, {"l", "x"}}, 0.75),
              f.execute());
}

TEST(LabeledItemTest, raw_score_and_plain_match_with_the_same_address_are_summed) {
    LabeledFixture f(R"(labeled(item,"label:l","celltype:double"))");
    f.add_label("x", {11, 14});
    f.setup();
    f.match(0, 1);
    f.match_raw(3, 3, 0.25);
    EXPECT_EQ(TensorSpec("tensor(l{})").add({{"l", "x"}}, 1.25), f.execute());
}

TEST(LabeledItemTest, position_field_is_named_without_zcurve_suffix) {
    for (const char* feature :
         {R"(labeled(item,"label:l","fields:f"))", R"(labeled(item,"label:l","fields:f","field:pos"))",
          R"(labeled(item,"label:l","fields:f","field:pos_zcurve"))"})
    {
        SCOPED_TRACE(feature);
        LabeledFixture f(feature);
        // a geoLocation term, searching the zcurve attribute of the position field "pos"
        auto* geo = f.test.getQueryEnv().getBuilder().addAttributeNode("pos_zcurve");
        geo->setUniqueId(16);
        f.test.getQueryEnv().addLocation(GeoLocationSpec{"pos_zcurve", GeoLocation(GeoLocation::Point{0, 0})});
        f.add_label("g", {16});
        f.setup();
        f.match_raw(5, f.test.getIndexEnv().getFieldByName("pos_zcurve")->id(), 0.5);
        EXPECT_EQ(TensorSpec("tensor<float>(f{},l{})").add({{"f", "pos"}, {"l", "g"}}, 0.5), f.execute());
    }
}

TEST(LabeledItemTest, ordinary_field_with_zcurve_suffix_keeps_its_name) {
    for (const char* feature :
         {R"(labeled(item,"label:l","fields:f"))", R"(labeled(item,"label:l","fields:f","field:manual_zcurve"))",
          R"(labeled(item,"label:l","fields:f","field:manual"))"})
    {
        SCOPED_TRACE(feature);
        LabeledFixture f(feature);
        auto*          term = f.test.getQueryEnv().getBuilder().addAttributeNode("manual_zcurve");
        term->setUniqueId(16);
        f.add_label("m", {16});
        f.setup();
        f.match(5, f.test.getIndexEnv().getFieldByName("manual_zcurve")->id());
        if (std::string(feature).find("field:manual\"") != std::string::npos) {
            // 'manual' is no position field, as the query has no geo location for it
            EXPECT_EQ(TensorSpec("tensor<float>(f{},l{})"), f.execute());
        } else {
            EXPECT_EQ(TensorSpec("tensor<float>(f{},l{})").add({{"f", "manual_zcurve"}, {"l", "m"}}, 1), f.execute());
        }
    }
}

TEST(LabeledItemTest, no_match_gives_empty_tensor) {
    LabeledFixture f(R"(labeled(item,"label:l"))");
    f.add_label("x", {11});
    f.setup();
    f.match(1, 2);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})"), f.execute());
}

TEST(LabeledItemTest, query_without_labels_gives_empty_tensor) {
    LabeledFixture f(R"(labeled(item,"label:l"))");
    f.setup();
    f.match(0, 1);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})"), f.execute());
}

TEST(LabeledItemTest, hidden_from_ranking_is_ignored) {
    LabeledFixture f(R"(labeled(item,"label:l"))");
    f.add_label("x", {11});
    f.setup();
    f.match(0, 1);
    f.tfmd(0, 1)->set_hidden_from_ranking();
    EXPECT_EQ(TensorSpec("tensor<float>(l{})"), f.execute());
}

TEST(LabeledItemTest, field_restricts_matches_and_skips_wrapper) {
    LabeledFixture f(R"(labeled(item,"label:l","field:bar"))");
    f.add_label("x", {11});
    f.add_label("y", {13});
    f.add_label("w", {15});
    f.setup();
    f.match(0, 1); // x in foo: ignored
    f.match(2, 2); // y in bar
    f.match_wrapper(2.5);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", "y"}}, 1), f.execute());
}

TEST(LabeledItemTest, field_restriction_gives_empty_tensor_when_only_other_fields_match) {
    LabeledFixture f(R"(labeled(item,"label:l","field:bar"))");
    f.add_label("x", {11});
    f.add_label("y", {13});
    f.add_label("w", {15});
    f.setup();
    f.match(0, 1);
    f.match(2, 1);
    f.match_wrapper(2.5);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})"), f.execute());
}

TEST(LabeledItemTest, field_dash_gives_only_wrappers) {
    for (const char* feature :
         {R"(labeled(item,"label:l","field:-"))", R"(labeled(item,"label:l","field:-","fields:f"))"})
    {
        SCOPED_TRACE(feature);
        LabeledFixture f(feature);
        f.add_label("x", {11});
        f.add_label("y", {13});
        f.add_label("w", {15});
        f.setup();
        f.match(0, 1);
        f.match(2, 2);
        f.match_wrapper(2.5);
        if (std::string(feature).find("fields:f") != std::string::npos) {
            EXPECT_EQ(TensorSpec("tensor<float>(f{},l{})").add({{"f", "-"}, {"l", "w"}}, 2.5), f.execute());
        } else {
            EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", "w"}}, 2.5), f.execute());
        }
    }
}

TEST(LabeledItemTest, field_dash_gives_empty_tensor_when_wrapper_does_not_match) {
    LabeledFixture f(R"(labeled(item,"label:l","field:-"))");
    f.add_label("x", {11});
    f.add_label("w", {15});
    f.setup();
    f.match(0, 1);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})"), f.execute());
}

TEST(LabeledItemTest, fields_dimension_gives_field_names_and_dash_for_wrapper) {
    LabeledFixture f(R"(labeled(item,"label:l","fields:f"))");
    f.add_label("y", {13});
    f.add_label("w", {15});
    f.add_label("t", {14});
    f.setup();
    f.match(2, 1);
    f.match(2, 2);
    f.match(3, 3);
    f.match_wrapper(3.0);
    EXPECT_EQ(TensorSpec("tensor<float>(f{},l{})")
                  .add({{"f", "foo"}, {"l", "y"}}, 1)
                  .add({{"f", "bar"}, {"l", "y"}}, 1)
                  .add({{"f", "tags"}, {"l", "t"}}, 1)
                  .add({{"f", "-"}, {"l", "w"}}, 3.0),
              f.execute());
}

TEST(LabeledItemTest, elements_dimension_gives_element_ids) {
    LabeledFixture f(R"(labeled(item,"label:l","elements:e"))");
    f.add_label("x", {11});
    f.add_label("z", {12});
    f.add_label("w", {15});
    f.setup();
    f.match(0, 1); // no positions: element 0
    f.match_positions(1, 2, {{1, 5}, {1, 5}, {3, 7}});
    f.match_wrapper(0.5);
    EXPECT_EQ(TensorSpec("tensor<float>(e{},l{})")
                  .add({{"e", "0"}, {"l", "x"}}, 1)
                  .add({{"e", "1"}, {"l", "z"}}, 1)
                  .add({{"e", "3"}, {"l", "z"}}, 1)
                  .add({{"e", "0"}, {"l", "w"}}, 0.5),
              f.execute());
}

TEST(LabeledItemTest, large_element_ids_are_reported) {
    // element ids above 9999999 are not encoded directly in the string id, but stored in the shared string repo
    LabeledFixture f(R"(labeled(item,"label:l","elements:e"))");
    f.add_label("z", {12});
    f.setup();
    f.match_positions(1, 2, {{7, 5}, {12345678, 5}});
    EXPECT_EQ(
        TensorSpec("tensor<float>(e{},l{})").add({{"e", "7"}, {"l", "z"}}, 1).add({{"e", "12345678"}, {"l", "z"}}, 1),
        f.execute());
}

TEST(LabeledItemTest, multi_value_attribute_match_is_skipped_with_elements_dimension) {
    for (bool elements : {false, true}) {
        SCOPED_TRACE(elements);
        LabeledFixture f(elements ? R"(labeled(item,"label:l","elements:e"))" : R"(labeled(item,"label:l"))");
        auto*          term = f.test.getQueryEnv().getBuilder().addAttributeNode("wset");
        term->setUniqueId(16);
        f.add_label("s", {16});
        f.add_label("x", {14});
        f.setup();
        // a term searching a multi-value attribute has a single position in element 0, whatever element matched
        f.match_positions(5, f.field_id("wset"), {{0, 1}});
        f.match(3, 3); // single-value attribute
        if (elements) {
            EXPECT_EQ(TensorSpec("tensor<float>(e{},l{})").add({{"e", "0"}, {"l", "x"}}, 1), f.execute());
        } else {
            EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", "s"}}, 1).add({{"l", "x"}}, 1), f.execute());
        }
    }
}

TEST(LabeledItemTest, raw_score_of_multi_value_attribute_is_in_element_zero) {
    LabeledFixture f(R"(labeled(item,"label:l","elements:e"))");
    // like dotProduct searching a weighted set attribute
    auto* term = f.test.getQueryEnv().getBuilder().addAttributeNode("wset");
    term->setUniqueId(16);
    f.add_label("s", {16});
    f.setup();
    f.match_raw(5, f.field_id("wset"), 2.5);
    EXPECT_EQ(TensorSpec("tensor<float>(e{},l{})").add({{"e", "0"}, {"l", "s"}}, 2.5), f.execute());
}

TEST(LabeledItemTest, labeled_same_element_item_gives_matched_elements) {
    LabeledFixture f(R"(labeled(item,"label:l","fields:f","elements:e"))");
    auto*          term = f.test.getQueryEnv().getBuilder().add_virtual_node("structs");
    term->setUniqueId(16);
    f.add_label("s", {16});
    f.setup();
    // the sameElement iterator unpacks one position per matching element
    f.match_positions(5, f.field_id("structs"), {{1, 1}, {4, 1}});
    EXPECT_EQ(TensorSpec("tensor<float>(e{},f{},l{})")
                  .add({{"e", "1"}, {"f", "structs"}, {"l", "s"}}, 1)
                  .add({{"e", "4"}, {"f", "structs"}, {"l", "s"}}, 1),
              f.execute());
}

TEST(LabeledItemTest, labels_are_split_on_comma) {
    LabeledFixture f(R"(labeled(item,"label.1:p","label.2:q","celltype:double"))");
    f.add_label("a,b", {11});
    f.add_label("c", {12});
    f.add_label("d,e,f", {13});
    f.setup();
    f.match(0, 1);
    f.match(1, 2);
    f.match(2, 1);
    EXPECT_EQ(TensorSpec("tensor(p{},q{})").add({{"p", "a"}, {"q", "b"}}, 1).add({{"p", "d"}, {"q", "e"}}, 1),
              f.execute());
}

TEST(LabeledItemTest, elements_dimension_gives_element_zero_for_multi_value_field_without_positions) {
    LabeledFixture f(R"(labeled(item,"label:l","elements:e"))");
    f.add_label("z", {12});
    f.setup();
    f.match(1, 2); // bar is an array, but without positions the element is not known
    EXPECT_EQ(TensorSpec("tensor<float>(e{},l{})").add({{"e", "0"}, {"l", "z"}}, 1), f.execute());
}

TEST(LabeledItemTest, fields_and_elements_dimensions_can_be_combined) {
    LabeledFixture f(R"(labeled(item,"label:l","fields:f","elements:e"))");
    f.add_label("y", {13});
    f.add_label("w", {15});
    f.setup();
    f.match(2, 1);
    f.match_positions(2, 2, {{2, 5}, {4, 5}});
    f.match_wrapper(1.5);
    EXPECT_EQ(TensorSpec("tensor<float>(e{},f{},l{})")
                  .add({{"e", "0"}, {"f", "foo"}, {"l", "y"}}, 1)
                  .add({{"e", "2"}, {"f", "bar"}, {"l", "y"}}, 1)
                  .add({{"e", "4"}, {"f", "bar"}, {"l", "y"}}, 1)
                  .add({{"e", "0"}, {"f", "-"}, {"l", "w"}}, 1.5),
              f.execute());
}

TEST(LabeledItemTest, four_label_parts_are_trimmed_and_shorter_labels_are_disregarded) {
    LabeledFixture f(R"(labeled(item,"label.1:p","label.2:q","label.3:r","label.4:s"))");
    f.add_label("a, b ,\tc,d ", {11});
    f.add_label("a,b,c", {12});
    f.add_label("e,f,g,h,i", {13});
    f.setup();
    f.match(0, 1);
    f.match(1, 2);
    f.match(2, 1);
    EXPECT_EQ(TensorSpec("tensor<float>(p{},q{},r{},s{})")
                  .add({{"p", "a"}, {"q", "b"}, {"r", "c"}, {"s", "d"}}, 1)
                  .add({{"p", "e"}, {"q", "f"}, {"r", "g"}, {"s", "h"}}, 1),
              f.execute());
}

TEST(LabeledItemTest, three_label_parts) {
    LabeledFixture f(R"(labeled(item,"label.1:p","label.2:q","label.3:r"))");
    f.add_label("a,b,c", {11});
    f.add_label("a,b", {12});
    f.setup();
    f.match(0, 1);
    f.match(1, 2);
    EXPECT_EQ(TensorSpec("tensor<float>(p{},q{},r{})").add({{"p", "a"}, {"q", "b"}, {"r", "c"}}, 1), f.execute());
}

TEST(LabeledItemTest, whole_label_is_not_trimmed) {
    LabeledFixture f(R"(labeled(item,"label:l"))");
    f.add_label(" a, b ", {11});
    f.setup();
    f.match(0, 1);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", " a, b "}}, 1), f.execute());
}

TEST(LabeledItemTest, cell_type_is_used_for_the_values) {
    for (const auto& [cell_type, wrapper_value] :
         std::vector<std::pair<std::string, double>>{
             {"int8", 2.0}, {"bfloat16", 2.5}, {"float", 2.5}, {"double", 2.5}})
    {
        SCOPED_TRACE(cell_type);
        LabeledFixture f("labeled(item,\"label:l\",\"celltype:" + cell_type + "\")");
        f.add_label("x", {11});
        f.add_label("w", {15});
        f.setup();
        f.match(0, 1);
        f.match_wrapper(2.5);
        std::string type = (cell_type == "double") ? "tensor(l{})" : "tensor<" + cell_type + ">(l{})";
        EXPECT_EQ(TensorSpec(type).add({{"l", "x"}}, 1).add({{"l", "w"}}, wrapper_value), f.execute());
    }
}

TEST(LabeledItemTest, labels_with_same_parts_are_combined) {
    LabeledFixture f(R"(labeled(item,"label.1:p"))");
    f.add_label("a,b", {11});
    f.add_label("a,c", {12});
    f.add_label("d", {13});
    f.add_label("a,w", {15});
    f.setup();
    f.match(0, 1);
    f.match(1, 2);
    f.match(2, 2);
    f.match_wrapper(2.0);
    EXPECT_EQ(TensorSpec("tensor<float>(p{})").add({{"p", "a"}}, 3.0).add({{"p", "d"}}, 1), f.execute());
}

TEST(LabeledItemTest, wrapper_with_several_labels_giving_the_same_address_is_counted_once) {
    LabeledFixture f(R"(labeled(item,"label.1:p"))");
    f.add_label("a,x", {15});
    f.add_label("a,y", {15});
    f.add_label("b,x", {15});
    f.setup();
    f.match_wrapper(2.0);
    EXPECT_EQ(TensorSpec("tensor<float>(p{})").add({{"p", "a"}}, 2.0).add({{"p", "b"}}, 2.0), f.execute());
}

double idf(uint32_t matching_doc_count) {
    return Bm25Utils::calculate_inverse_document_frequency({matching_doc_count, total_doc_count});
}

double bm25(double num_occs, double length, double avg_length, double inverse_doc_freq, double k1 = 1.2,
            double b = 0.75) {
    return inverse_doc_freq * num_occs * (k1 + 1) / (num_occs + k1 * (1 - b + b * length / avg_length));
}

TEST(LabeledBm25Test, score_per_label) {
    LabeledFixture f(R"(labeled(bm25,"label:l","celltype:double"))");
    f.add_label("x", {11});
    f.add_label("y", {12});
    f.add_label("w", {15});
    f.setup();
    f.match(0, 1, 3, 20);
    f.match(1, 2, 2, 4);
    f.match_wrapper(2.0); // no index field: ignored by bm25
    EXPECT_EQ(TensorSpec("tensor(l{})")
                  .add({{"l", "x"}}, bm25(3, 20, 10, idf(25)))
                  .add({{"l", "y"}}, bm25(2, 4, 5, idf(35))),
              f.execute());
}

TEST(LabeledBm25Test, score_is_summed_over_terms_and_fields) {
    LabeledFixture f(R"(labeled(bm25,"label:l","celltype:double"))");
    f.add_label("x", {11, 13});
    f.setup();
    f.match(0, 1, 3, 20);
    f.match(2, 1, 1, 20);
    f.match(2, 2, 2, 4);
    EXPECT_EQ(TensorSpec("tensor(l{})")
                  .add({{"l", "x"}}, bm25(3, 20, 10, idf(25)) + bm25(1, 20, 10, idf(45)) + bm25(2, 4, 5, idf(55))),
              f.execute());
}

TEST(LabeledBm25Test, term_with_several_labels_giving_the_same_address_is_counted_once) {
    LabeledFixture f(R"(labeled(bm25,"label.1:p","celltype:double"))");
    f.add_label("a,x", {11});
    f.add_label("a,y", {11, 13}); // term 11 again, and another term
    f.add_label("b,x", {11});
    f.setup();
    f.match(0, 1, 3, 20);
    f.match(2, 1, 1, 20);
    EXPECT_EQ(TensorSpec("tensor(p{})")
                  .add({{"p", "a"}}, bm25(3, 20, 10, idf(25)) + bm25(1, 20, 10, idf(45)))
                  .add({{"p", "b"}}, bm25(3, 20, 10, idf(25))),
              f.execute());
}

TEST(LabeledBm25Test, fields_dimension_and_field_filter) {
    LabeledFixture f(R"(labeled(bm25,"label:l","fields:f","celltype:double"))");
    f.add_label("x", {11, 13});
    f.setup();
    f.match(0, 1, 3, 20);
    f.match(2, 1, 1, 20);
    f.match(2, 2, 2, 4);
    EXPECT_EQ(TensorSpec("tensor(f{},l{})")
                  .add({{"f", "foo"}, {"l", "x"}}, bm25(3, 20, 10, idf(25)) + bm25(1, 20, 10, idf(45)))
                  .add({{"f", "bar"}, {"l", "x"}}, bm25(2, 4, 5, idf(55))),
              f.execute());
    LabeledFixture g(R"(labeled(bm25,"label:l","field:bar","celltype:double"))");
    g.add_label("x", {11, 13});
    g.setup();
    g.match(0, 1, 3, 20);
    g.match(2, 1, 1, 20);
    g.match(2, 2, 2, 4);
    EXPECT_EQ(TensorSpec("tensor(l{})").add({{"l", "x"}}, bm25(2, 4, 5, idf(55))), g.execute());
}

TEST(LabeledBm25Test, raw_score_gives_no_score) {
    for (const char* feature : {R"(labeled(bm25,"label:l"))", R"(labeled(bm25,"label:l","elements:e"))"}) {
        SCOPED_TRACE(feature);
        LabeledFixture f(feature);
        f.add_label("x", {11});
        f.setup();
        f.match_raw(0, 1, 0.5); // like a geoLocation searching a position field in streaming search
        EXPECT_EQ(0u, f.execute().cells().size());
    }
}

TEST(LabeledBm25Test, missing_interleaved_features_gives_degraded_score) {
    LabeledFixture f(R"(labeled(bm25,"label:l","celltype:double"))");
    f.add_label("x", {11});
    f.setup();
    f.match(0, 1, 0, 0);
    EXPECT_EQ(TensorSpec("tensor(l{})").add({{"l", "x"}}, idf(25)), f.execute());
}

TEST(LabeledBm25Test, elements_dimension_uses_element_length) {
    LabeledFixture f(R"(labeled(bm25,"label:l","elements:e","celltype:double"))");
    f.add_label("y", {12});
    f.setup();
    f.match_positions(1, 2, {{0, 4}, {0, 4}, {2, 8}});
    EXPECT_EQ(TensorSpec("tensor(e{},l{})")
                  .add({{"e", "0"}, {"l", "y"}}, bm25(2, 4, 5, idf(35)))
                  .add({{"e", "2"}, {"l", "y"}}, bm25(1, 8, 5, idf(35))),
              f.execute());
}

TEST(LabeledBm25Test, elements_dimension_gives_no_score_without_positions) {
    LabeledFixture f(R"(labeled(bm25,"label:l","elements:e","celltype:double"))");
    f.add_label("x", {11});
    f.add_label("y", {12});
    f.setup();
    f.match(0, 1, 3, 20); // interleaved features only
    f.match(1, 2, 2, 4);
    EXPECT_EQ(TensorSpec("tensor(e{},l{})"), f.execute());
}

TEST(LabeledBm25Test, elements_dimension_with_fields_dimension) {
    LabeledFixture f(R"(labeled(bm25,"label:l","fields:f","elements:e","celltype:double"))");
    f.test.getIndexEnv().getProperties().add("bm25(foo).averageElementLength", "10");
    f.test.getIndexEnv().getProperties().add("bm25(bar).averageElementLength", "5");
    f.add_label("x", {13});
    f.setup();
    f.match_positions(2, 1, {{0, 20}});
    f.match_positions(2, 2, {{1, 4}, {1, 4}});
    EXPECT_EQ(TensorSpec("tensor(e{},f{},l{})")
                  .add({{"e", "0"}, {"f", "foo"}, {"l", "x"}}, bm25(1, 20, 10, idf(45)))
                  .add({{"e", "1"}, {"f", "bar"}, {"l", "x"}}, bm25(2, 4, 5, idf(55))),
              f.execute());
}

TEST(LabeledBm25Test, average_element_length_property_is_used_with_elements_dimension) {
    LabeledFixture f(R"(labeled(bm25,"label:l","elements:e","celltype:double"))");
    f.test.getIndexEnv().getProperties().add("bm25(bar).k1", "1.5");
    f.test.getIndexEnv().getProperties().add("bm25(bar).averageElementLength", "16");
    f.test.getIndexEnv().getProperties().add("bm25(bar).averageFieldLength", "99"); // not used
    f.add_label("y", {12});
    f.setup();
    f.match_positions(1, 2, {{0, 4}, {0, 4}, {2, 8}});
    EXPECT_EQ(TensorSpec("tensor(e{},l{})")
                  .add({{"e", "0"}, {"l", "y"}}, bm25(2, 4, 16, idf(35), 1.5))
                  .add({{"e", "2"}, {"l", "y"}}, bm25(1, 8, 16, idf(35), 1.5)),
              f.execute());
}

TEST(LabeledBm25Test, tuning_properties_of_bm25_are_used) {
    LabeledFixture f(R"(labeled(bm25,"label:l","celltype:double"))");
    f.test.getIndexEnv().getProperties().add("bm25(foo).k1", "1.5");
    f.test.getIndexEnv().getProperties().add("bm25(foo).b", "0.5");
    f.test.getIndexEnv().getProperties().add("bm25(foo).averageFieldLength", "16");
    f.add_label("x", {11});
    f.setup();
    f.match(0, 1, 3, 20);
    EXPECT_EQ(TensorSpec("tensor(l{})").add({{"l", "x"}}, bm25(3, 20, 16, idf(25), 1.5, 0.5)), f.execute());
}

TEST(LabeledBm25Test, float_cells_by_default) {
    LabeledFixture f(R"(labeled(bm25,"label:l"))");
    f.add_label("x", {11});
    f.setup();
    f.match(0, 1, 3, 20);
    EXPECT_EQ(TensorSpec("tensor<float>(l{})").add({{"l", "x"}}, float(bm25(3, 20, 10, idf(25)))), f.execute());
}

} // namespace

GTEST_MAIN_RUN_ALL_TESTS()
