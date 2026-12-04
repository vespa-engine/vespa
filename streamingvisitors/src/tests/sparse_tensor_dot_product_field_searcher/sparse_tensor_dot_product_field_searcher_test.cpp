// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/check_require.h>
#include <vespa/document/base/fieldpath.h>
#include <vespa/document/datatype/tensor_data_type.h>
#include <vespa/document/fieldvalue/tensorfieldvalue.h>
#include <vespa/eval/eval/fast_value.h>
#include <vespa/eval/eval/simple_value.h>
#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/eval/eval/value_type.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/fef/simpletermdata.h>
#include <vespa/searchlib/fef/test/indexenvironment.h>
#include <vespa/searchlib/query/streaming/sparse_tensor_dot_product_query_node.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/issue.h>
#include <vespa/vsm/searcher/mock_field_searcher_env.h>
#include <vespa/vsm/searcher/sparse_tensor_dot_product_field_searcher.h>
#include <vespa/vsm/vsm/fieldsearchspec.h>

using namespace search::fef;
using namespace search::streaming;
using namespace vespalib::eval;
using namespace vsm;

using document::FieldPathEntry;
using document::TensorDataType;
using document::TensorFieldValue;
using vespalib::Issue;

using Labels = SparseTensorDotProductQueryNode::Labels;
using FieldScores = std::vector<std::pair<uint32_t, double>>;

namespace {

std::unique_ptr<SparseTensorDotProductQueryNode> make_node(Labels labels) {
    return std::make_unique<SparseTensorDotProductQueryNode>(nullptr, "my_tensor_field", std::move(labels), 7,
                                                             search::query::Weight(100));
}

struct MyIssues : Issue::Handler {
    std::vector<std::string> list;
    Issue::Binding           capture;
    MyIssues() : list(), capture(Issue::listen(*this)) {}
    ~MyIssues() override;
    void handle(const Issue& issue) override { list.push_back(issue.message()); }
};

MyIssues::~MyIssues() = default;

} // namespace

struct MockQuery {
    std::vector<std::unique_ptr<SparseTensorDotProductQueryNode>> nodes;
    QueryTermList                                                 term_list;
    MockQuery& add(Labels labels) {
        nodes.push_back(make_node(std::move(labels)));
        term_list.push_back(nodes.back().get());
        return *this;
    }
    SparseTensorDotProductQueryNode& get(size_t idx) const {
        CHECK(idx < nodes.size());
        return *nodes[idx];
    }
    void reset() {
        for (auto term : term_list) {
            term->reset();
        }
    }
};

class SparseTensorDotProductSearcherTest : public testing::Test {
public:
    vsm::test::MockFieldSearcherEnv     env;
    ValueType                           tensor_type;
    TensorDataType                      data_type;
    vsm::FieldIdT                       field_id;
    MockQuery                           query;
    SparseTensorDotProductFieldSearcher searcher;
    SimpleTermData                      term_data;
    MatchData::UP                       match_data;
    search::fef::test::IndexEnvironment index_env;

    SparseTensorDotProductSearcherTest() : SparseTensorDotProductSearcherTest("tensor(x{})") {}
    explicit SparseTensorDotProductSearcherTest(const std::string& field_type_spec)
        : env(),
          tensor_type(ValueType::from_spec(field_type_spec)),
          data_type(tensor_type),
          field_id(2),
          query(),
          searcher(field_id),
          term_data(),
          match_data(MatchData::makeTestInstance(1, 1)),
          index_env() {
        term_data.addField(field_id).setHandle(0);
        env.field_paths->resize(field_id + 1);
        (*env.field_paths)[field_id].push_back(std::make_unique<FieldPathEntry>(data_type, "my_tensor_field"));
    }
    ~SparseTensorDotProductSearcherTest() override;
    void prepare() { env.prepare(searcher, query.term_list); }
    TensorFieldValue field_value(const std::string& spec_expr) {
        TensorFieldValue fv(data_type);
        fv = SimpleValue::from_spec(TensorSpec::from_expr(spec_expr));
        return fv;
    }
    void match(const std::string& spec_expr, bool use_fast_value = false) {
        TensorFieldValue fv(data_type);
        auto             spec = TensorSpec::from_expr(spec_expr);
        if (use_fast_value) {
            fv = value_from_spec(spec, FastValueBuilderFactory::get());
        } else {
            fv = SimpleValue::from_spec(spec);
        }
        query.reset();
        searcher.onValue(fv);
    }
    void expect_match(const std::string& spec_expr, double exp_score, SparseTensorDotProductQueryNode& node,
                      bool use_fast_value = false) {
        match(spec_expr, use_fast_value);
        EXPECT_TRUE(node.evaluate()) << spec_expr;
        EXPECT_EQ((FieldScores{{field_id, exp_score}}), node.get_field_scores()) << spec_expr;
    }
    void expect_not_match(const std::string& spec_expr, SparseTensorDotProductQueryNode& node) {
        match(spec_expr);
        EXPECT_FALSE(node.evaluate()) << spec_expr;
    }
};

SparseTensorDotProductSearcherTest::~SparseTensorDotProductSearcherTest() = default;

TEST_F(SparseTensorDotProductSearcherTest, documents_with_any_query_label_match) {
    query.add({{"a", 1.0}, {"b", 1.5}, {"c", -3.0}});
    auto& node = query.get(0);
    prepare();

    expect_match("tensor(x{}):{a:1,b:2}", 4.0, node);
    expect_match("tensor(x{}):{b:10,c:1,d:7}", 12.0, node, true);
    // Matches even when the dot product is zero or negative
    expect_match("tensor(x{}):{a:3,c:1}", 0.0, node);
    expect_match("tensor(x{}):{c:2}", -6.0, node);
    expect_match("tensor(x{}):{a:0}", 0.0, node);
    expect_not_match("tensor(x{}):{d:5}", node);
    expect_not_match("tensor(x{}):{}", node);
}

TEST_F(SparseTensorDotProductSearcherTest, duplicate_query_labels_use_last_weight) {
    query.add({{"a", 1.0}, {"a", 2.5}});
    auto& node = query.get(0);
    prepare();
    expect_match("tensor(x{}):{a:2}", 5.0, node);
}

TEST_F(SparseTensorDotProductSearcherTest, term_without_labels_never_matches) {
    query.add({});
    auto& node = query.get(0);
    prepare();
    expect_not_match("tensor(x{}):{a:1}", node);
}

TEST_F(SparseTensorDotProductSearcherTest, multiple_terms_are_handled_independently) {
    query.add({{"a", 1.0}});
    query.add({{"b", 2.0}});
    prepare();
    match("tensor(x{}):{a:3}");
    EXPECT_EQ((FieldScores{{field_id, 3.0}}), query.get(0).get_field_scores());
    EXPECT_FALSE(query.get(1).evaluate());
    match("tensor(x{}):{a:3,b:4}");
    EXPECT_EQ((FieldScores{{field_id, 3.0}}), query.get(0).get_field_scores());
    EXPECT_EQ((FieldScores{{field_id, 8.0}}), query.get(1).get_field_scores());
}

TEST_F(SparseTensorDotProductSearcherTest, scores_from_multiple_fields_are_unpacked_per_field) {
    query.add({{"a", 1.0}, {"c", 3.0}});
    auto&                   node = query.get(0);
    constexpr vsm::FieldIdT other_field_id = 3;
    env.field_paths->resize(other_field_id + 1);
    (*env.field_paths)[other_field_id].push_back(std::make_unique<FieldPathEntry>(data_type, "my_other_field"));
    SparseTensorDotProductFieldSearcher other_searcher(other_field_id);
    prepare();
    env.prepare(other_searcher, query.term_list);
    TermFieldMatchData& tfmd = *match_data->resolveTermField(0);

    query.reset();
    searcher.onValue(field_value("tensor(x{}):{a:2}"));
    other_searcher.onValue(field_value("tensor(x{}):{c:1}"));
    EXPECT_TRUE(node.evaluate());
    EXPECT_EQ((FieldScores{{field_id, 2.0}, {other_field_id, 3.0}}), node.get_field_scores());
    node.unpack_match_data(1, term_data, *match_data, index_env, search::common::ElementIds::select_all());
    EXPECT_TRUE(tfmd.has_ranking_data(1));
    EXPECT_EQ(2.0, tfmd.getRawScore());
}

class SparseTensorDotProductSearcherFloatFieldTest : public SparseTensorDotProductSearcherTest {
public:
    SparseTensorDotProductSearcherFloatFieldTest() : SparseTensorDotProductSearcherTest("tensor<float>(y{})") {}
};

TEST_F(SparseTensorDotProductSearcherFloatFieldTest, field_cell_type_and_dimension_name_are_used) {
    query.add({{"a", 0.5}, {"b", 2.0}});
    auto& node = query.get(0);
    prepare();
    expect_match("tensor<float>(y{}):{a:3,b:0.25}", 2.0, node);
    expect_not_match("tensor<float>(y{}):{c:3}", node);
}

class SparseTensorDotProductSearcherDenseFieldTest : public SparseTensorDotProductSearcherTest {
public:
    SparseTensorDotProductSearcherDenseFieldTest() : SparseTensorDotProductSearcherTest("tensor(x[2])") {}
};

TEST_F(SparseTensorDotProductSearcherDenseFieldTest, dense_field_is_not_supported) {
    query.add({{"0", 1.0}});
    query.add({{"1", 1.0}});
    MyIssues issues;
    prepare();
    // Reported once for the field, not once per term
    EXPECT_EQ((std::vector<std::string>{"Tensor type for field 2 is 'tensor(x[2])', but expected it to be a "
                                        "sparse tensor with one mapped dimension"}),
              issues.list);
    match("tensor(x[2]):[3,4]");
    EXPECT_FALSE(query.get(0).evaluate());
    EXPECT_FALSE(query.get(1).evaluate());
}

TEST(SparseTensorDotProductFieldSearchSpecTest, term_reconfigures_field_without_search_method) {
    using Searchmethod = vespa::config::search::vsm::VsmfieldsConfig::Fieldspec::Searchmethod;
    auto            node = make_node({{"a", 1.0}});
    FieldSearchSpec none_spec(3, "my_tensor_field", Searchmethod::NONE, search::Normalizing::NONE, "", 0);
    none_spec.reconfig(*node);
    EXPECT_NE(nullptr, dynamic_cast<const SparseTensorDotProductFieldSearcher*>(&none_spec.searcher()));
    FieldSearchSpec string_spec(3, "my_string_field", Searchmethod::AUTOUTF8, search::Normalizing::NONE, "", 0);
    string_spec.reconfig(*node);
    EXPECT_EQ(nullptr, dynamic_cast<const SparseTensorDotProductFieldSearcher*>(&string_spec.searcher()));
}

GTEST_MAIN_RUN_ALL_TESTS()
