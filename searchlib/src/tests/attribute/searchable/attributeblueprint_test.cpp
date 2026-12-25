// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/check_require.h>
#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/searchcommon/attribute/config.h>
#include <vespa/searchcommon/attribute/iattributecontext.h>
#include <vespa/searchlib/attribute/attribute.h>
#include <vespa/searchlib/attribute/attribute_blueprint_factory.h>
#include <vespa/searchlib/attribute/attribute_read_guard.h>
#include <vespa/searchlib/attribute/attributecontext.h>
#include <vespa/searchlib/attribute/attributefactory.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/fef/matchdatalayout.h>
#include <vespa/searchlib/query/tree/location.h>
#include <vespa/searchlib/query/tree/point.h>
#include <vespa/searchlib/query/tree/simplequery.h>
#include <vespa/searchlib/query/tree/string_term_vector.h>
#include <vespa/searchlib/queryeval/fake_requestcontext.h>
#include <vespa/searchlib/queryeval/filter_wrapper.h>
#include <vespa/searchlib/queryeval/leaf_blueprints.h>
#include <vespa/searchlib/queryeval/nearest_neighbor_blueprint.h>
#include <vespa/searchlib/queryeval/sparse_tensor_dot_product_blueprint.h>
#include <vespa/searchlib/queryeval/sparse_tensor_wand_blueprint.h>
#include <vespa/searchlib/tensor/dense_tensor_attribute.h>
#include <vespa/searchlib/test/attribute_builder.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/issue.h>

#include <vespa/log/log.h>
LOG_SETUP("attributeblueprint_test");

using search::AttributeGuard;
using search::AttributeVector;
using search::IAttributeManager;
using search::attribute::IAttributeContext;
using search::attribute::test::AttributeBuilder;
using search::fef::MatchData;
using search::fef::TermFieldMatchData;
using search::query::Location;
using search::query::Node;
using search::query::Point;
using search::query::SimpleDotProduct;
using search::query::SimpleInTerm;
using search::query::SimpleLocationTerm;
using search::query::SimplePrefixTerm;
using search::query::SimpleStringTerm;
using search::query::SimpleWandTerm;
using search::query::SimpleWeightedSetTerm;
using search::query::StringTermVector;
using search::query::Weight;
using search::queryeval::Blueprint;
using search::queryeval::EmptyBlueprint;
using search::queryeval::FakeRequestContext;
using search::queryeval::FieldSpec;
using search::queryeval::FilterWrapper;
using search::queryeval::NearestNeighborBlueprint;
using search::queryeval::SearchIterator;
using search::queryeval::SimpleResult;
using search::queryeval::SparseTensorDotProductBlueprint;
using search::queryeval::SparseTensorWandBlueprint;
using std::string;
using std::vector;
using vespalib::Issue;
using vespalib::eval::TensorSpec;
using vespalib::eval::Value;
using vespalib::eval::ValueType;
using namespace search::attribute;
using namespace search;

namespace {

const string field = "field";

class MyAttributeManager : public IAttributeManager {
    AttributeVector::SP _attribute_vector;

public:
    MyAttributeManager(MyAttributeManager&& rhs)
        : IAttributeManager(), _attribute_vector(std::move(rhs._attribute_vector)) {}

    MyAttributeManager(AttributeVector::SP attr) : _attribute_vector(std::move(attr)) {}

    AttributeGuard::UP getAttribute(std::string_view) const override {
        return std::make_unique<AttributeGuard>(_attribute_vector);
    }

    std::unique_ptr<attribute::AttributeReadGuard> getAttributeReadGuard(std::string_view,
                                                                         bool stableEnumGuard) const override {
        if (_attribute_vector) {
            return _attribute_vector->makeReadGuard(stableEnumGuard);
        } else {
            return std::unique_ptr<attribute::AttributeReadGuard>();
        }
    }
    void getAttributeList(vector<AttributeGuard>&) const override { CHECK(!"Not implemented"); }
    IAttributeContext::UP createContext() const override {
        CHECK(!"Not implemented");
        return IAttributeContext::UP();
    }

    void asyncForAttribute(std::string_view, std::unique_ptr<IAttributeFunctor>) const override {
        CHECK(!"Not implemented");
    }

    std::shared_ptr<attribute::ReadableAttributeVector> readable_attribute_vector(std::string_view) const override {
        return _attribute_vector;
    }
};

constexpr uint32_t DOCID_LIMIT = 4;

bool do_search(const Node& node, IAttributeManager& attribute_manager, bool expect_attribute_search_context = true) {
    AttributeContext             ac(attribute_manager);
    FakeRequestContext           requestContext(&ac);
    MatchData::UP                md(MatchData::makeTestInstance(1, 1));
    AttributeBlueprintFactory    source;
    search::fef::MatchDataLayout mdl;
    Blueprint::UP                result = source.createBlueprint(requestContext, FieldSpec(field, 0, 0), node, mdl);
    CHECK(result.get());
    EXPECT_TRUE(mdl.empty());
    EXPECT_TRUE(!result->getState().estimate().empty);
    EXPECT_EQ(DOCID_LIMIT, result->getState().estimate().estHits);
    if (expect_attribute_search_context) {
        EXPECT_TRUE(result->get_attribute_search_context() != nullptr);
    } else {
        EXPECT_TRUE(result->get_attribute_search_context() == nullptr);
    }
    result->basic_plan(true, DOCID_LIMIT);
    result->fetchPostings(queryeval::ExecuteInfo::FULL);
    SearchIterator::UP iterator = result->createSearch(*md);
    CHECK((bool)iterator);
    iterator->initRange(1, DOCID_LIMIT);
    EXPECT_TRUE(!iterator->seek(1));
    EXPECT_TRUE(!iterator->seek(2));
    return iterator->seek(3);
}

bool search_for_term(const string& term, IAttributeManager& attribute_manager) {
    SimpleStringTerm node(term, "field", 0, Weight(0));
    bool             ret = do_search(node, attribute_manager);
    return ret;
}

template <typename ChildType, typename ParentType> ChildType& downcast(ParentType& parent) {
    auto* result = dynamic_cast<ChildType*>(&parent);
    CHECK(result != nullptr);
    return *result;
}

AttributeVector::SP make_string_attribute(std::initializer_list<std::string> values) {
    Config cfg(BasicType::STRING, CollectionType::SINGLE);
    return AttributeBuilder(field, cfg).fill(values).get();
}

AttributeVector::SP make_string_attribute(const std::string& value) {
    return make_string_attribute({"", "", value});
}

AttributeVector::SP make_wset_string_attribute(std::initializer_list<std::initializer_list<std::string>> values) {
    Config cfg(BasicType::STRING, CollectionType::WSET);
    // fast-search is needed to trigger use of DirectAttributeBlueprint.
    cfg.setFastSearch(true);
    return AttributeBuilder(field, cfg).fill_array(values).get();
}

AttributeVector::SP make_int_attribute(int32_t value) {
    Config cfg(BasicType::INT32, CollectionType::SINGLE);
    return AttributeBuilder(field, cfg).fill({-1, -1, value}).get();
}

AttributeVector::SP make_fast_search_long_attribute(int32_t value) {
    Config cfg(BasicType::INT64, CollectionType::SINGLE);
    cfg.setFastSearch(true);
    return AttributeBuilder(field, cfg).fill({-1, -1, value}).get();
}

MyAttributeManager makeAttributeManager(const std::string& value) {
    return MyAttributeManager(make_string_attribute(value));
}

MyAttributeManager makeAttributeManager(int64_t value) {
    return MyAttributeManager(make_int_attribute(value));
}

MyAttributeManager makeFastSearchLongAttribute(int64_t value) {
    return MyAttributeManager(make_fast_search_long_attribute(value));
}

} // namespace

TEST(AttributeBlueprintTest, require_that_iterators_can_be_created) {
    auto attribute_manager = makeAttributeManager("foo");

    EXPECT_TRUE(search_for_term("foo", attribute_manager));
}

TEST(AttributeBlueprintTest, require_that_range_terms_work) {
    auto attribute_manager = makeAttributeManager(int64_t(42));

    EXPECT_TRUE(search_for_term("[23;46]", attribute_manager));
    EXPECT_TRUE(!search_for_term("[10;23]", attribute_manager));
    EXPECT_TRUE(!search_for_term(">43", attribute_manager));
    EXPECT_TRUE(search_for_term("[10;]", attribute_manager));
}

TEST(AttributeBlueprintTest, require_that_prefix_terms_work) {
    auto attribute_manager = makeAttributeManager("foo");

    SimplePrefixTerm node("fo", "field", 0, Weight(0));
    EXPECT_TRUE(do_search(node, attribute_manager));
}

TEST(AttributeBlueprintTest, require_that_location_terms_work) {
    // 0xcc is z-curve for (10, 10).
    auto attribute_manager = makeAttributeManager(int64_t(0xcc));
    {
        SimpleLocationTerm node(Location(Point{10, 10}, 3, 0), field, 0, Weight(0));
        EXPECT_TRUE(do_search(node, attribute_manager, false));
    }
    {
        SimpleLocationTerm node(Location(Point{100, 100}, 3, 0), field, 0, Weight(0));
        EXPECT_TRUE(!do_search(node, attribute_manager, false));
    }
    {
        SimpleLocationTerm node(Location(Point{13, 13}, 4, 0), field, 0, Weight(0));
        EXPECT_TRUE(!do_search(node, attribute_manager, false));
    }
    {
        SimpleLocationTerm node(Location(Point{10, 13}, 3, 0), field, 0, Weight(0));
        EXPECT_TRUE(do_search(node, attribute_manager, false));
    }
}

TEST(AttributeBlueprintTest, require_that_fast_search_location_terms_work) {
    // 0xcc is z-curve for (10, 10).
    auto attribute_manager = makeFastSearchLongAttribute(int64_t(0xcc));

    SimpleLocationTerm node(Location(Point{10, 10}, 3, 0), field, 0, Weight(0));
#if 0
    EXPECT_TRUE(search(node, attribute_manager));
    node = SimpleLocationTerm(Location(Point{100, 100}, 3, 0),field, 0, Weight(0));
    EXPECT_TRUE(!search(node, attribute_manager));
    node = SimpleLocationTerm(Location(Point{13, 13}, 4, 0),field, 0, Weight(0));
    EXPECT_TRUE(!search(node, attribute_manager));
    node = SimpleLocationTerm(Location(Point{10, 13}, 3, 0),field, 0, Weight(0));
    EXPECT_TRUE(search(node, attribute_manager));
#endif
}

AttributeVector::SP make_tensor_attribute(const std::string& name, const std::string& tensor_spec) {
    Config cfg(BasicType::TENSOR, CollectionType::SINGLE);
    cfg.setTensorType(ValueType::from_spec(tensor_spec));
    return AttributeFactory::createAttribute(name, cfg);
}

AttributeVector::SP make_int_attribute(const std::string& name) {
    Config cfg(BasicType::INT32, CollectionType::SINGLE);
    return AttributeFactory::createAttribute(name, cfg);
}

using BFC = Blueprint::FilterConstraint;

class BlueprintFactoryFixture {
public:
    AttributeVector::SP       attr;
    MyAttributeManager        mgr;
    std::string               attr_name;
    AttributeContext          attr_ctx;
    FakeRequestContext        request_ctx;
    AttributeBlueprintFactory source;

    BlueprintFactoryFixture(AttributeVector::SP attr_in)
        : attr(attr_in),
          mgr(attr_in),
          attr_name(attr_in->getName()),
          attr_ctx(mgr),
          request_ctx(&attr_ctx),
          source() {}
    ~BlueprintFactoryFixture() {}
    Blueprint::UP create_blueprint(const Node& term) {
        search::fef::MatchDataLayout mdl;
        auto result = source.createBlueprint(request_ctx, FieldSpec(attr_name, 0, 0), term, mdl);
        EXPECT_TRUE(mdl.empty());
        result->basic_plan(true, DOCID_LIMIT);
        result->fetchPostings(queryeval::ExecuteInfo::FULL);
        return result;
    }
    void expect_document_weight_attribute() { EXPECT_TRUE(attr->as_docid_with_weight_posting_store() != nullptr); }
    void expect_filter_search(const SimpleResult& upper_and_lower, const Node& term) {
        expect_filter_search(upper_and_lower, upper_and_lower, term);
    }
    void expect_filter_search(const SimpleResult& upper, const SimpleResult& lower, const Node& term) {
        auto blueprint = create_blueprint(term);
        auto upper_itr = blueprint->createFilterSearch(BFC::UPPER_BOUND);
        auto lower_itr = blueprint->createFilterSearch(BFC::LOWER_BOUND);
        EXPECT_EQ(upper, SimpleResult().search(*upper_itr, DOCID_LIMIT));
        EXPECT_EQ(lower, SimpleResult().search(*lower_itr, DOCID_LIMIT));
    }
    void expect_filter_wrapper(const Node& term) {
        auto blueprint = create_blueprint(term);
        auto itr = blueprint->createFilterSearch(BFC::UPPER_BOUND);
        downcast<FilterWrapper>(*itr);
    }
};

class NearestNeighborFixture : public BlueprintFactoryFixture {
public:
    NearestNeighborFixture(AttributeVector::SP attr_in) : BlueprintFactoryFixture(std::move(attr_in)) {}
    ~NearestNeighborFixture() {}
    void set_query_tensor(const TensorSpec& tensor_spec) {
        request_ctx.set_query_tensor("query_tensor", tensor_spec);
    }
    Blueprint::UP create_blueprint() {
        query::NearestNeighborTerm::HnswParams hnsw_params;
        hnsw_params.distance_threshold = 100100.25;
        hnsw_params.explore_additional_hits = 33;
        query::NearestNeighborTerm term("query_tensor", attr_name, 0, Weight(0), 7, true, std::nullopt, hnsw_params);
        return BlueprintFactoryFixture::create_blueprint(term);
    }
};

void expect_nearest_neighbor_blueprint(const std::string& attribute_tensor_type_spec, const TensorSpec& query_tensor,
                                       const TensorSpec& converted_query_tensor) {
    NearestNeighborFixture f(make_tensor_attribute(field, attribute_tensor_type_spec));
    f.set_query_tensor(query_tensor);

    auto        result = f.create_blueprint();
    const auto& nearest = downcast<const NearestNeighborBlueprint>(*result);
    EXPECT_EQ(attribute_tensor_type_spec, nearest.get_attribute_tensor().getTensorType().to_spec());
    EXPECT_EQ(converted_query_tensor, spec_from_value(nearest.get_query_tensor()));
    EXPECT_EQ(7u, nearest.get_target_hits());
    EXPECT_FALSE(nearest.get_quantize_query());
}

TEST(AttributeBlueprintTest, nearest_neighbor_blueprint_is_created_by_attribute_blueprint_factory) {
    TensorSpec x_2_double = TensorSpec("tensor(x[2])").add({{"x", 0}}, 3).add({{"x", 1}}, 5);
    TensorSpec x_2_float = TensorSpec("tensor<float>(x[2])").add({{"x", 0}}, 3).add({{"x", 1}}, 5);

    // same cell type:
    expect_nearest_neighbor_blueprint("tensor(x[2])", x_2_double, x_2_double);
    expect_nearest_neighbor_blueprint("tensor<float>(x[2])", x_2_float, x_2_float);
    // converts cell type internally:
    expect_nearest_neighbor_blueprint("tensor(x[2])", x_2_float, x_2_float);
    expect_nearest_neighbor_blueprint("tensor<float>(x[2])", x_2_double, x_2_double);
}

void expect_empty_blueprint(AttributeVector::SP attr, const TensorSpec& query_tensor,
                            bool insert_query_tensor = true) {
    NearestNeighborFixture f(attr);
    if (insert_query_tensor) {
        f.set_query_tensor(query_tensor);
    }
    auto result = f.create_blueprint();
    EXPECT_TRUE(dynamic_cast<EmptyBlueprint*>(result.get()) != nullptr);
}

void expect_empty_blueprint(AttributeVector::SP attr) {
    expect_empty_blueprint(std::move(attr), TensorSpec("double"), false);
}

TEST(AttributeBlueprintTest, empty_blueprint_is_created_when_nearest_neighbor_term_is_invalid) {
    TensorSpec sparse_x = TensorSpec("tensor(x{})").add({{"x", "0"}}, 3);
    TensorSpec dense_y_2 = TensorSpec("tensor(y[2])").add({{"y", 0}}, 3).add({{"y", 1}}, 5);
    TensorSpec dense_x_3 = TensorSpec("tensor(x[3])").add({{"x", 0}}, 3).add({{"x", 1}}, 5).add({{"x", 2}}, 7);
    expect_empty_blueprint(make_int_attribute(field));                              // attribute is not a tensor
    expect_empty_blueprint(make_tensor_attribute(field, "tensor(x{})"));            // attribute is not a dense tensor
    expect_empty_blueprint(make_tensor_attribute(field, "tensor(x[2],y[2])"));      // tensor type is not of order 1
    expect_empty_blueprint(make_tensor_attribute(field, "tensor(x[2])"));           // query tensor not found
    expect_empty_blueprint(make_tensor_attribute(field, "tensor(x[2])"), sparse_x); // query tensor is not dense
    expect_empty_blueprint(make_tensor_attribute(field, "tensor(x[2])"),
                           dense_y_2); // tensor types are not compatible
    expect_empty_blueprint(make_tensor_attribute(field, "tensor(x[2])"), dense_x_3); // tensor types are not same size
}

Blueprint::UP make_sparse_tensor_wand_blueprint(AttributeVector::SP attr, const TensorSpec* query_tensor,
                                                double score_threshold = 1.5) {
    BlueprintFactoryFixture f(std::move(attr));
    if (query_tensor != nullptr) {
        f.request_ctx.set_query_tensor("query_tensor", *query_tensor);
    }
    query::SimpleSparseTensorWandTerm term("query_tensor", f.attr_name, 0, Weight(0), 7, score_threshold);
    return f.create_blueprint(term);
}

TEST(AttributeBlueprintTest, sparse_tensor_wand_blueprint_is_created_by_attribute_blueprint_factory) {
    TensorSpec  sparse_x = TensorSpec("tensor(x{})").add({{"x", "a"}}, 3);
    auto        result = make_sparse_tensor_wand_blueprint(make_tensor_attribute(field, "tensor(x{})"), &sparse_x);
    const auto& wand = downcast<const SparseTensorWandBlueprint>(*result);
    EXPECT_EQ(7u, wand.get_target_hits());
    EXPECT_EQ(1.5, wand.get_score_threshold());
}

TEST(AttributeBlueprintTest, empty_blueprint_is_created_when_sparse_tensor_wand_term_is_invalid) {
    TensorSpec sparse_x = TensorSpec("tensor(x{})").add({{"x", "a"}}, 3);
    TensorSpec sparse_y = TensorSpec("tensor(y{})").add({{"y", "a"}}, 3);
    TensorSpec dense_x = TensorSpec("tensor(x[2])").add({{"x", 0}}, 3);
    auto       is_empty = [](const Blueprint::UP& bp) { return dynamic_cast<EmptyBlueprint*>(bp.get()) != nullptr; };
    // attribute is not a tensor
    EXPECT_TRUE(is_empty(make_sparse_tensor_wand_blueprint(make_int_attribute(field), &sparse_x)));
    // attribute is not a sparse tensor
    EXPECT_TRUE(is_empty(make_sparse_tensor_wand_blueprint(make_tensor_attribute(field, "tensor(x[2])"), &dense_x)));
    // query tensor not found
    EXPECT_TRUE(is_empty(make_sparse_tensor_wand_blueprint(make_tensor_attribute(field, "tensor(x{})"), nullptr)));
    // tensor types differ
    EXPECT_TRUE(is_empty(make_sparse_tensor_wand_blueprint(make_tensor_attribute(field, "tensor(x{})"), &sparse_y)));
}

struct MyIssues : Issue::Handler {
    std::vector<std::string> list;
    Issue::Binding           capture;
    MyIssues() : list(), capture(Issue::listen(*this)) {}
    ~MyIssues() override;
    void handle(const Issue& issue) override { list.push_back(issue.message()); }
};
MyIssues::~MyIssues() = default;

AttributeVector::SP make_tensor_attribute_with_label_postings(const std::string& name,
                                                              const std::string& tensor_spec) {
    Config cfg(BasicType::TENSOR, CollectionType::SINGLE, true);
    cfg.setTensorType(ValueType::from_spec(tensor_spec));
    cfg.set_tensor_label_postings(true);
    return AttributeFactory::createAttribute(name, cfg);
}

TEST(AttributeBlueprintTest, sparse_tensor_wand_uses_label_postings_when_available) {
    TensorSpec sparse_x = TensorSpec("tensor(x{})").add({{"x", "a"}}, 3);
    auto result = make_sparse_tensor_wand_blueprint(make_tensor_attribute_with_label_postings(field, "tensor(x{})"),
                                                    &sparse_x, 0.0);
    const auto& wand = downcast<const SparseTensorWandBlueprint>(*result);
    EXPECT_TRUE(wand.uses_postings());
    result = make_sparse_tensor_wand_blueprint(make_tensor_attribute(field, "tensor(x{})"), &sparse_x, 0.0);
    EXPECT_FALSE(downcast<const SparseTensorWandBlueprint>(*result).uses_postings());
}

TEST(AttributeBlueprintTest, negative_sparse_tensor_wand_score_threshold_with_label_postings_gives_empty_blueprint) {
    TensorSpec sparse_x = TensorSpec("tensor(x{})").add({{"x", "a"}}, 3);
    MyIssues   issues;
    auto result = make_sparse_tensor_wand_blueprint(make_tensor_attribute_with_label_postings(field, "tensor(x{})"),
                                                    &sparse_x, -1.0);
    EXPECT_TRUE(dynamic_cast<EmptyBlueprint*>(result.get()) != nullptr);
    ASSERT_EQ(1u, issues.list.size());
    EXPECT_EQ("SparseTensorWandTerm(field, query_tensor): Score threshold (-1) must not be negative for attribute "
              "with 'searchable-labels'. Returning empty blueprint",
              issues.list[0]);
    // negative threshold is fine without label postings
    result = make_sparse_tensor_wand_blueprint(make_tensor_attribute(field, "tensor(x{})"), &sparse_x, -1.0);
    EXPECT_TRUE(dynamic_cast<SparseTensorWandBlueprint*>(result.get()) != nullptr);
    EXPECT_EQ(1u, issues.list.size());
}

Blueprint::UP make_sparse_tensor_dot_product_blueprint(AttributeVector::SP attr) {
    BlueprintFactoryFixture                 f(std::move(attr));
    query::SimpleSparseTensorDotProductTerm term({{"a", 1.5}, {"b", -2.0}}, f.attr_name, 0, Weight(0));
    return f.create_blueprint(term);
}

TEST(AttributeBlueprintTest, sparse_tensor_dot_product_blueprint_is_created_by_attribute_blueprint_factory) {
    auto        result = make_sparse_tensor_dot_product_blueprint(make_tensor_attribute(field, "tensor(x{})"));
    const auto& dp = downcast<const SparseTensorDotProductBlueprint>(*result);
    SparseTensorDotProductBlueprint::Labels expect = {{"a", 1.5}, {"b", -2.0}};
    EXPECT_EQ(expect, dp.get_labels());
    EXPECT_FALSE(dp.uses_postings());
    result =
        make_sparse_tensor_dot_product_blueprint(make_tensor_attribute_with_label_postings(field, "tensor(x{})"));
    EXPECT_TRUE(downcast<const SparseTensorDotProductBlueprint>(*result).uses_postings());
}

TEST(AttributeBlueprintTest, empty_blueprint_is_created_when_sparse_tensor_dot_product_term_is_invalid) {
    MyIssues issues;
    auto     is_empty = [](const Blueprint::UP& bp) { return dynamic_cast<EmptyBlueprint*>(bp.get()) != nullptr; };
    EXPECT_TRUE(is_empty(make_sparse_tensor_dot_product_blueprint(make_int_attribute(field))));
    EXPECT_TRUE(is_empty(make_sparse_tensor_dot_product_blueprint(make_tensor_attribute(field, "tensor(x[2])"))));
    EXPECT_TRUE(is_empty(make_sparse_tensor_dot_product_blueprint(make_tensor_attribute(field, "tensor(x{},y{})"))));
    ASSERT_EQ(3u, issues.list.size());
    EXPECT_EQ("SparseTensorDotProductTerm(field): Attribute is not a tensor. Returning empty blueprint",
              issues.list[0]);
}

TEST(AttributeBlueprintTest, empty_blueprint_is_created_when_term_weight_is_too_big_to_encode) {
    MyIssues                issues;
    BlueprintFactoryFixture f(make_string_attribute({"foo", "x", "foo"}));
    auto is_empty = [](const Blueprint::UP& bp) { return dynamic_cast<EmptyBlueprint*>(bp.get()) != nullptr; };
    SimpleStringTerm ok_term("foo", field, 0, Weight((1 << 29) - 1));
    EXPECT_FALSE(is_empty(f.create_blueprint(ok_term)));
    EXPECT_TRUE(issues.list.empty());
    SimpleStringTerm big_term("foo", field, 0, Weight(1 << 29));
    EXPECT_TRUE(is_empty(f.create_blueprint(big_term)));
    ASSERT_EQ(1u, issues.list.size());
    EXPECT_EQ("Failed to create blueprint for term in attribute field 'field': "
              "Number '536870912' too big, must extend encoding. Returning empty blueprint",
              issues.list[0]);
}

TEST(AttributeBlueprintTest, attribute_field_blueprint_creates_exact_filter_search) {
    BlueprintFactoryFixture f(make_string_attribute({"foo", "x", "foo"}));
    SimpleStringTerm        term("foo", field, 0, Weight(0));
    f.expect_filter_search(SimpleResult({1, 3}), term);
    f.expect_filter_wrapper(term);
}

TEST(AttributeBlueprintTest, direct_attribute_blueprint_creates_exact_filter_search) {
    BlueprintFactoryFixture f(make_wset_string_attribute({{"foo"}, {}, {"foo"}}));
    f.expect_document_weight_attribute();
    SimpleStringTerm term("foo", field, 0, Weight(0));
    f.expect_filter_search(SimpleResult({1, 3}), term);
    f.expect_filter_wrapper(term);
}

TEST(AttributeBlueprintTest, direct_wand_blueprint_creates_or_like_filter_search) {
    BlueprintFactoryFixture f(make_wset_string_attribute({{"foo"}, {"x"}, {"bar"}}));
    f.expect_document_weight_attribute();
    SimpleWandTerm term(2, field, 0, Weight(0), DOCID_LIMIT, 1000, 1.0);
    term.addTerm("foo", Weight(10));
    term.addTerm("bar", Weight(20));
    f.expect_filter_search(SimpleResult({1, 3}), SimpleResult(), term);
}

TEST(AttributeBlueprintTest, direct_weighted_set_blueprint_creates_or_like_filter_search) {
    BlueprintFactoryFixture f(make_wset_string_attribute({{"foo"}, {"x"}, {"bar"}}));
    f.expect_document_weight_attribute();
    {
        SimpleWeightedSetTerm term(2, field, 0, Weight(0));
        term.addTerm("foo", Weight(10));
        term.addTerm("bar", Weight(20));
        f.expect_filter_search(SimpleResult({1, 3}), term);
    }
    {
        SimpleDotProduct term(2, field, 0, Weight(0));
        term.addTerm("foo", Weight(10));
        term.addTerm("bar", Weight(20));
        f.expect_filter_search(SimpleResult({1, 3}), term);
    }
    {
        auto stv = std::make_unique<StringTermVector>(2);
        stv->addTerm("foo");
        stv->addTerm("bar");
        SimpleInTerm term(std::move(stv), SimpleInTerm::Type::STRING, field, 0, Weight(0));
        f.expect_filter_search(SimpleResult({1, 3}), term);
    }
}

TEST(AttributeBlueprintTest, attribute_weighted_set_blueprint_creates_or_like_filter_search) {
    BlueprintFactoryFixture f(make_string_attribute({"foo", "x", "bar"}));
    {
        SimpleWeightedSetTerm term(2, field, 0, Weight(0));
        term.addTerm("foo", Weight(10));
        term.addTerm("bar", Weight(20));
        f.expect_filter_search(SimpleResult({1, 3}), term);
    }
    {
        auto stv = std::make_unique<StringTermVector>(2);
        stv->addTerm("foo");
        stv->addTerm("bar");
        SimpleInTerm term(std::move(stv), SimpleInTerm::Type::STRING, field, 0, Weight(0));
        f.expect_filter_search(SimpleResult({1, 3}), term);
    }
}

GTEST_MAIN_RUN_ALL_TESTS()
