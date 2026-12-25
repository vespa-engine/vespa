// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

// Tests of SparseTensorFieldSearcher with both sparseTensorWand and sparseTensorDotProduct terms.
// The tests for each kind of term are in sparse_tensor_wand_test.cpp and sparse_tensor_dot_product_test.cpp.

#include <vespa/document/base/fieldpath.h>
#include <vespa/document/datatype/tensor_data_type.h>
#include <vespa/document/fieldvalue/tensorfieldvalue.h>
#include <vespa/eval/eval/simple_value.h>
#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/eval/eval/value_type.h>
#include <vespa/searchlib/fef/indexproperties.h>
#include <vespa/searchlib/query/streaming/sparse_tensor_dot_product_query_node.h>
#include <vespa/searchlib/query/streaming/sparse_tensor_wand_query_node.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/objects/nbostream.h>
#include <vespa/vespalib/util/issue.h>
#include <vespa/vsm/searcher/mock_field_searcher_env.h>
#include <vespa/vsm/searcher/sparse_tensor_field_searcher.h>
#include <vespa/vsm/vsm/fieldsearchspec.h>

using namespace search::streaming;
using namespace vespalib::eval;
using namespace vsm;

using document::FieldPathEntry;
using document::TensorDataType;
using document::TensorFieldValue;
using FieldScores = std::vector<std::pair<uint32_t, double>>;

namespace {

struct MyIssues : vespalib::Issue::Handler {
    std::vector<std::string> list;
    vespalib::Issue::Binding capture;
    MyIssues() : list(), capture(vespalib::Issue::listen(*this)) {}
    ~MyIssues() override;
    void handle(const vespalib::Issue& issue) override { list.push_back(issue.message()); }
};

MyIssues::~MyIssues() = default;

} // namespace

class SparseTensorFieldSearcherTest : public testing::Test {
public:
    vsm::test::MockFieldSearcherEnv env;
    ValueType                       tensor_type;
    TensorDataType                  data_type;
    vsm::FieldIdT                   field_id;
    SparseTensorWandQueryNode       wand_node;
    SparseTensorDotProductQueryNode dot_product_node;
    QueryTermList                   term_list;
    SparseTensorFieldSearcher       searcher;

    SparseTensorFieldSearcherTest()
        : env(),
          tensor_type(ValueType::from_spec("tensor(x{})")),
          data_type(tensor_type),
          field_id(2),
          wand_node(nullptr, "qt", "my_tensor_field", 100, 3.5, 7, search::query::Weight(100)),
          dot_product_node(nullptr, "my_tensor_field", {{"a", 2.0}, {"d", -1.0}}, 8, search::query::Weight(100)),
          term_list(),
          searcher(field_id) {
        env.field_paths->resize(field_id + 1);
        (*env.field_paths)[field_id].push_back(std::make_unique<FieldPathEntry>(data_type, "my_tensor_field"));
        auto tensor = SimpleValue::from_spec(TensorSpec::from_expr("tensor(x{}):{a:1,b:1,c:3}"));
        search::fef::indexproperties::type::QueryFeature::set(env.index_env.getProperties(), "qt",
                                                              tensor->type().to_spec());
        vespalib::nbostream stream;
        vespalib::eval::encode_value(*tensor, stream);
        env.query_props.add("qt", std::string_view(stream.peek(), stream.size()));
    }
    ~SparseTensorFieldSearcherTest() override;
    void match(const std::string& spec_expr) {
        TensorFieldValue fv(data_type);
        fv = SimpleValue::from_spec(TensorSpec::from_expr(spec_expr));
        wand_node.reset();
        dot_product_node.reset();
        searcher.onValue(fv);
    }
};

SparseTensorFieldSearcherTest::~SparseTensorFieldSearcherTest() = default;

TEST_F(SparseTensorFieldSearcherTest, wand_and_dot_product_terms_can_search_the_same_field) {
    term_list = {&wand_node, &dot_product_node};
    MyIssues issues;
    env.prepare(searcher, term_list);
    EXPECT_TRUE(issues.list.empty());

    // wand: 1*1 + 1*2 + 3*1 = 6, dot product: 2*1 = 2
    match("tensor(x{}):{a:1,b:2,c:1}");
    EXPECT_EQ((FieldScores{{field_id, 6.0}}), wand_node.get_field_scores());
    EXPECT_EQ((FieldScores{{field_id, 2.0}}), dot_product_node.get_field_scores());

    // wand: 1 is below the score threshold, dot product: 2*1 - 1*4 = -2
    match("tensor(x{}):{a:1,d:4}");
    EXPECT_FALSE(wand_node.evaluate());
    EXPECT_EQ((FieldScores{{field_id, -2.0}}), dot_product_node.get_field_scores());

    // wand: 3*2 = 6, dot product: no matching labels
    match("tensor(x{}):{c:2}");
    EXPECT_EQ((FieldScores{{field_id, 6.0}}), wand_node.get_field_scores());
    EXPECT_FALSE(dot_product_node.evaluate());
}

TEST(SparseTensorFieldSearchSpecTest, field_is_reconfigured_once_for_both_kinds_of_terms) {
    using Searchmethod = vespa::config::search::vsm::VsmfieldsConfig::Fieldspec::Searchmethod;
    SparseTensorWandQueryNode wand_node(nullptr, "qt", "my_tensor_field", 10, 0.0, 7, search::query::Weight(100));
    SparseTensorDotProductQueryNode dot_product_node(nullptr, "my_tensor_field", {{"a", 1.0}}, 8,
                                                     search::query::Weight(100));
    for (bool wand_first : {true, false}) {
        SCOPED_TRACE(wand_first ? "wand first" : "dot product first");
        FieldSearchSpec spec(3, "my_tensor_field", Searchmethod::NONE, search::Normalizing::NONE, "", 0);
        spec.reconfig(wand_first ? static_cast<const QueryTerm&>(wand_node) : dot_product_node);
        spec.reconfig(wand_first ? static_cast<const QueryTerm&>(dot_product_node) : wand_node);
        EXPECT_NE(nullptr, dynamic_cast<const SparseTensorFieldSearcher*>(&spec.searcher()));
    }
}

GTEST_MAIN_RUN_ALL_TESTS()
