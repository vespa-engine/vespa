// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/eval/eval/fast_value.h>
#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/searchcommon/attribute/config.h>
#include <vespa/searchlib/attribute/attributefactory.h>
#include <vespa/searchlib/attribute/i_docid_with_float_weight_posting_store.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/queryeval/executeinfo.h>
#include <vespa/searchlib/queryeval/sparse_tensor_wand_blueprint.h>
#include <vespa/searchlib/queryeval/sparse_tensor_wand_search.h>
#include <vespa/searchlib/tensor/direct_tensor_attribute.h>
#include <vespa/searchlib/tensor/direct_tensor_posting_attribute.h>
#include <vespa/searchlib/tensor/serialized_fast_value_attribute.h>
#include <vespa/searchlib/tensor/serialized_tensor_posting_attribute.h>
#include <vespa/searchlib/tensor/tensor_attribute.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/exceptions.h>

#include <limits>

using search::AttributeFactory;
using search::AttributeVector;
using search::DocidWithFloatWeightIterator;
using search::attribute::BasicType;
using search::attribute::CollectionType;
using search::attribute::Config;
using search::fef::MatchData;
using search::fef::TermFieldMatchData;
using search::queryeval::Blueprint;
using search::queryeval::ExecuteInfo;
using search::queryeval::FieldSpec;
using search::queryeval::MatchingPhase;
using search::queryeval::SparseTensorWandBlueprint;
using search::queryeval::SparseTensorWandSearch;
using search::tensor::DirectTensorAttribute;
using search::tensor::DirectTensorPostingAttribute;
using search::tensor::SerializedFastValueAttribute;
using search::tensor::SerializedTensorPostingAttribute;
using search::tensor::TensorAttribute;
using vespalib::IllegalArgumentException;
using vespalib::eval::CellType;
using vespalib::eval::FastValueBuilderFactory;
using vespalib::eval::TensorSpec;
using vespalib::eval::Value;
using vespalib::eval::ValueType;

namespace {

constexpr uint32_t docid_limit = 9;

struct Hit {
    uint32_t docid;
    double   score;
    bool operator==(const Hit& rhs) const noexcept { return docid == rhs.docid && score == rhs.score; }
};

std::ostream& operator<<(std::ostream& os, const Hit& hit) {
    return os << "{" << hit.docid << ", " << hit.score << "}";
}

using Hits = std::vector<Hit>;

std::vector<uint32_t> docids(const Hits& hits) {
    std::vector<uint32_t> result;
    for (const auto& hit : hits) {
        result.push_back(hit.docid);
    }
    return result;
}

std::unique_ptr<Value> make_value(const TensorSpec& spec) {
    return vespalib::eval::value_from_spec(spec, FastValueBuilderFactory::get());
}

struct TestParam {
    const char* type_spec;
    bool        fast_search;
    bool        label_postings = false;
};

std::ostream& operator<<(std::ostream& os, const TestParam& param) {
    return os << param.type_spec << (param.fast_search ? " fast-search" : "")
              << (param.label_postings ? " label-postings" : "");
}

class SparseTensorWandTest : public ::testing::TestWithParam<TestParam> {
protected:
    std::string                      _type_spec;
    std::shared_ptr<TensorAttribute> _attr;
    std::unique_ptr<Value>           _query_tensor;

    SparseTensorWandTest() : _type_spec(GetParam().type_spec), _attr(), _query_tensor() {
        Config cfg(BasicType::TENSOR, CollectionType::SINGLE);
        cfg.setTensorType(ValueType::from_spec(_type_spec));
        if (GetParam().label_postings) {
            cfg.setFastSearch(GetParam().fast_search);
            cfg.set_tensor_label_postings(true);
            if (GetParam().fast_search) {
                _attr = std::make_shared<DirectTensorPostingAttribute>("field", cfg);
            } else {
                _attr = std::make_shared<SerializedTensorPostingAttribute>("field", cfg);
            }
        } else if (GetParam().fast_search) {
            _attr = std::make_shared<DirectTensorAttribute>("field", cfg);
        } else {
            _attr = std::make_shared<SerializedFastValueAttribute>("field", cfg);
        }
        _attr->addReservedDoc();
        _attr->addDocs(docid_limit - 1);
        // query:          a:1, b:1, c:3
        set_tensor(1, {{"a", 1}, {"b", 2}});  // 3
        set_tensor(2, {{"c", 1}});            // 3
        set_tensor(3, {{"d", 5}});            // 0
        set_tensor(4, {{"a", 4}});            // 4
        set_tensor(5, {{"b", 10}, {"c", 1}}); // 13
        // doc 6 has no tensor                // 0
        set_tensor(7, {{"a", -1}});          // -1
        set_tensor(8, {{"a", 2}, {"b", 1}}); // 3
        _attr->commit();
        _query_tensor = make_value(spec({{"a", 1}, {"b", 1}, {"c", 3}}));
    }
    ~SparseTensorWandTest() override;

    TensorSpec spec(std::vector<std::pair<std::string, double>> cells) const {
        TensorSpec result(_type_spec);
        for (const auto& [label, value] : cells) {
            result.add({{"x", label}}, value);
        }
        return result;
    }

    void set_tensor(uint32_t docid, std::vector<std::pair<std::string, double>> cells) {
        _attr->setTensor(docid, *make_value(spec(std::move(cells))));
    }

    std::unique_ptr<SparseTensorWandBlueprint> make_blueprint(uint32_t target_hits, double score_threshold,
                                                              const Value& query_tensor) {
        SparseTensorWandBlueprint::validate(*_attr, query_tensor, score_threshold);
        return std::make_unique<SparseTensorWandBlueprint>(FieldSpec("field", 0, 0), *_attr, query_tensor,
                                                           target_hits, score_threshold);
    }

    std::unique_ptr<SparseTensorWandBlueprint> make_blueprint(uint32_t target_hits, double score_threshold) {
        return make_blueprint(target_hits, score_threshold, *_query_tensor);
    }

    bool label_postings() const noexcept { return GetParam().label_postings; }
    CellType cell_type() const noexcept { return _attr->getTensorType().cell_type(); }

    static Hits find_matches(Blueprint& blueprint, bool strict) {
        blueprint.basic_plan(strict, docid_limit);
        blueprint.fetchPostings(ExecuteInfo::FULL);
        auto                md = MatchData::makeTestInstance(1, 1);
        TermFieldMatchData& tfmd = *md->resolveTermField(0);
        auto                itr = blueprint.createSearch(*md);
        if (!blueprint.getState().estimate().empty) { // empty search is always strict
            EXPECT_EQ(strict, itr->is_strict() == vespalib::Trinary::True);
        }
        Hits hits;
        itr->initRange(1, docid_limit);
        for (uint32_t docid = 1; docid < docid_limit; ++docid) {
            if (itr->seek(docid)) {
                itr->unpack(docid);
                hits.push_back({docid, tfmd.getRawScore()});
            } else if (strict) {
                docid = itr->getDocId() - 1;
            }
        }
        return hits;
    }
};

SparseTensorWandTest::~SparseTensorWandTest() = default;

TEST_P(SparseTensorWandTest, all_documents_scoring_above_threshold_match_when_heap_is_large) {
    auto bp = make_blueprint(100, 0.0);
    Hits expect = {{1, 3.0}, {2, 3.0}, {4, 4.0}, {5, 13.0}, {8, 3.0}};
    EXPECT_EQ(expect, find_matches(*bp, true));
    bp = make_blueprint(100, 0.0);
    EXPECT_EQ(expect, find_matches(*bp, false));
}

TEST_P(SparseTensorWandTest, initial_score_threshold_is_used) {
    auto bp = make_blueprint(100, 3.5);
    Hits expect = {{4, 4.0}, {5, 13.0}};
    EXPECT_EQ(expect, find_matches(*bp, true));
    if (label_postings()) {
        EXPECT_THROW(make_blueprint(100, -2.0), IllegalArgumentException);
        return;
    }
    bp = make_blueprint(100, -2.0);
    expect = {{1, 3.0}, {2, 3.0}, {3, 0.0}, {4, 4.0}, {5, 13.0}, {6, 0.0}, {7, -1.0}, {8, 3.0}};
    EXPECT_EQ(expect, find_matches(*bp, true));
}

TEST_P(SparseTensorWandTest, score_threshold_is_raised_when_heap_is_full) {
    // scores are batched; after 4 hits (docs 1, 2, 4, 5) the heap threshold is raised to 4, and doc 8 is not a hit
    auto bp = make_blueprint(2, 0.0);
    Hits expect = {{1, 3.0}, {2, 3.0}, {4, 4.0}, {5, 13.0}};
    EXPECT_EQ(expect, find_matches(*bp, true));
    bp = make_blueprint(2, 0.0);
    EXPECT_EQ(expect, find_matches(*bp, false));
}

TEST_P(SparseTensorWandTest, later_matching_phases_use_original_threshold_without_updating_heap) {
    auto bp = make_blueprint(2, 0.0);
    EXPECT_EQ(4u, find_matches(*bp, true).size());
    bp->set_matching_phase(MatchingPhase::SECOND_PHASE);
    Hits expect = {{1, 3.0}, {2, 3.0}, {4, 4.0}, {5, 13.0}, {8, 3.0}};
    EXPECT_EQ(expect, find_matches(*bp, true));
}

TEST_P(SparseTensorWandTest, label_postings_are_used_when_available) {
    auto bp = make_blueprint(100, 0.0);
    EXPECT_EQ(label_postings(), bp->uses_postings());
    // a: docs 1, 4, 7, 8; b: docs 1, 5, 8; c: docs 2, 5 => 9 postings, capped at number of docs
    EXPECT_EQ(9u, bp->getState().estimate().estHits);
    EXPECT_FALSE(bp->getState().estimate().empty);
}

TEST_P(SparseTensorWandTest, negative_score_threshold_is_rejected_with_label_postings) {
    if (label_postings()) {
        EXPECT_THROW(SparseTensorWandBlueprint::validate(*_attr, *_query_tensor, -0.5), IllegalArgumentException);
        EXPECT_THROW(SparseTensorWandBlueprint(FieldSpec("field", 0, 0), *_attr, *_query_tensor, 100, -0.5),
                     IllegalArgumentException);
    } else {
        EXPECT_NO_THROW(SparseTensorWandBlueprint::validate(*_attr, *_query_tensor, -0.5));
    }
    EXPECT_NO_THROW(SparseTensorWandBlueprint::validate(*_attr, *_query_tensor, 0.0));
}

TEST_P(SparseTensorWandTest, hit_estimate_is_based_on_label_postings) {
    auto query = make_value(spec({{"c", 3}}));
    auto bp = make_blueprint(100, 0.0, *query);
    EXPECT_EQ(label_postings() ? 2u : 9u, bp->getState().estimate().estHits);
    Hits expect = {{2, 3.0}, {5, 3.0}};
    EXPECT_EQ(expect, find_matches(*bp, true));
    bp = make_blueprint(100, 0.0, *query);
    EXPECT_EQ(expect, find_matches(*bp, false));
}

TEST_P(SparseTensorWandTest, query_with_unknown_labels_gives_no_hits) {
    auto query = make_value(spec({{"x", 1}, {"y", 2}}));
    auto bp = make_blueprint(100, 0.0, *query);
    EXPECT_EQ(label_postings(), bp->getState().estimate().empty);
    EXPECT_EQ(Hits(), find_matches(*bp, true));
    bp = make_blueprint(100, 0.0, *query);
    EXPECT_EQ(Hits(), find_matches(*bp, false));
}

TEST_P(SparseTensorWandTest, strict_iterator_with_postings_skips_documents_without_query_labels) {
    auto bp = make_blueprint(100, 0.0);
    bp->basic_plan(true, docid_limit);
    bp->fetchPostings(ExecuteInfo::FULL);
    auto md = MatchData::makeTestInstance(1, 1);
    auto itr = bp->createSearch(*md);
    itr->initRange(1, docid_limit);
    EXPECT_FALSE(itr->seek(3)); // doc 3 has label d only
    EXPECT_EQ(4u, itr->getDocId());
    EXPECT_FALSE(itr->seek(6)); // doc 6 has no tensor, doc 7 has a negative score
    EXPECT_EQ(8u, itr->getDocId());
    EXPECT_TRUE(itr->seek(8));
    EXPECT_FALSE(itr->seek(9));
    EXPECT_TRUE(itr->isAtEnd());
}

TEST_P(SparseTensorWandTest, posting_lists_are_ordered_by_full_score_range) {
    if (!label_postings()) {
        GTEST_SKIP() << "only used with label postings";
    }
    const auto* store = _attr->label_posting_store();
    ASSERT_NE(nullptr, store);
    auto                                      snapshot = store->get_dictionary_snapshot();
    std::vector<DocidWithFloatWeightIterator> postings;
    for (const char* label : {"a", "b", "c"}) {
        auto result = store->lookup(label, snapshot);
        ASSERT_TRUE(result.posting_idx.valid());
        postings.push_back(store->create(result.posting_idx));
    }
    // posting weights: a in [-1, 4] (4 of 8 docs), b in [1, 10] (3 of 8 docs), c in [1, 1] (2 of 8 docs).
    // the skip value of a term is (1 - p_hit) * (max contribution - min contribution), where the
    // contribution range includes 0 (documents not in the posting list).
    //
    // query a:1, b:-1, c:1 gives contributions a in [-1, 4], b in [-10, 0], c in [0, 1]:
    // a: 4/8 * 5 = 2.5, b: 5/8 * 10 = 6.25, c: 6/8 * 1 = 0.75.
    // b can only lower the score (max score 0), but still comes first.
    std::vector<uint32_t> expect = {1, 0, 2};
    EXPECT_EQ(expect, SparseTensorWandSearch::posting_order(postings, {1.0f, -1.0f, 1.0f}, docid_limit));
    // query a:1, b:1, c:3 gives contributions a in [-1, 4], b in [0, 10], c in [0, 3]:
    // a: 4/8 * 5 = 2.5, b: 5/8 * 10 = 6.25, c: 6/8 * 3 = 2.25.
    // the negative weight of doc 7 in a puts it before c.
    expect = {1, 0, 2};
    EXPECT_EQ(expect, SparseTensorWandSearch::posting_order(postings, {1.0f, 1.0f, 3.0f}, docid_limit));
    // query a:-1, b:0, c:3 gives contributions a in [-4, 1], b in [0, 0], c in [0, 3]:
    // a: 4/8 * 5 = 2.5, b: 0, c: 6/8 * 3 = 2.25.
    expect = {0, 2, 1};
    EXPECT_EQ(expect, SparseTensorWandSearch::posting_order(postings, {-1.0f, 0.0f, 3.0f}, docid_limit));
}

TEST_P(SparseTensorWandTest, infinite_cell_values_are_handled) {
    if (cell_type() == CellType::INT8) {
        GTEST_SKIP() << "int8 cells cannot be infinite";
    }
    constexpr double inf = std::numeric_limits<double>::infinity();
    set_tensor(3, {{"a", inf}});
    set_tensor(6, {{"c", -inf}});
    _attr->commit();
    auto bp = make_blueprint(100, 3.5);
    Hits expect = {{3, inf}, {4, 4.0}, {5, 13.0}};
    EXPECT_EQ(expect, find_matches(*bp, true));
    bp = make_blueprint(100, 3.5);
    EXPECT_EQ(expect, find_matches(*bp, false));
    bp = make_blueprint(100, 1e300);
    expect = {{3, inf}};
    // with label postings, the infinite cell is capped to the max float posting weight,
    // which is not enough to pass the threshold in the posting check.
    EXPECT_EQ(label_postings() ? Hits() : expect, find_matches(*bp, true));
    bp = make_blueprint(100, 1e300);
    EXPECT_EQ(expect, find_matches(*bp, false));
}

TEST_P(SparseTensorWandTest, finite_cell_values_for_labels_with_infinite_cells_are_handled) {
    if (cell_type() == CellType::INT8) {
        GTEST_SKIP() << "int8 cells cannot be infinite";
    }
    constexpr double inf = std::numeric_limits<double>::infinity();
    // labels a and b both have an infinite cell, capped to the max float posting weight
    set_tensor(3, {{"a", inf}});
    set_tensor(6, {{"b", inf}});
    // contributions far below the max posting weight of the labels
    set_tensor(7, {{"a", 2e30}, {"b", -1e30}}); // 1e30
    // a large negative contribution from a label with an infinite cell
    set_tensor(2, {{"a", -1e30}, {"c", 1}}); // -1e30
    // a small negative contribution from a label with an infinite cell
    set_tensor(8, {{"a", -1}, {"c", 2}}); // 5
    _attr->commit();
    std::vector<uint32_t> expect = {3, 4, 5, 6, 7, 8};
    auto                  bp = make_blueprint(100, 3.5);
    EXPECT_EQ(expect, docids(find_matches(*bp, true)));
    bp = make_blueprint(100, 3.5);
    EXPECT_EQ(expect, docids(find_matches(*bp, false)));
    expect = {3, 6};
    bp = make_blueprint(100, 1e300);
    // with label postings, the capped posting weights cannot pass the threshold in the posting check
    EXPECT_EQ(label_postings() ? std::vector<uint32_t>() : expect, docids(find_matches(*bp, true)));
    bp = make_blueprint(100, 1e300);
    EXPECT_EQ(expect, docids(find_matches(*bp, false)));
}

TEST_P(SparseTensorWandTest, nan_cell_values_are_not_hits) {
    if (cell_type() == CellType::INT8) {
        GTEST_SKIP() << "int8 cells cannot be NaN";
    }
    set_tensor(3, {{"a", std::numeric_limits<double>::quiet_NaN()}});
    _attr->commit();
    auto bp = make_blueprint(100, 0.0);
    Hits expect = {{1, 3.0}, {2, 3.0}, {4, 4.0}, {5, 13.0}, {8, 3.0}};
    EXPECT_EQ(expect, find_matches(*bp, true));
    bp = make_blueprint(100, 0.0);
    EXPECT_EQ(expect, find_matches(*bp, false));
}

TEST_P(SparseTensorWandTest, double_cell_values_not_representable_as_float_are_handled) {
    if (cell_type() != CellType::DOUBLE) {
        GTEST_SKIP() << "only double cells can be rounded when stored as float posting weights";
    }
    // the exact scores of docs 3 and 6 are tiny but positive, while rounding the cells to the
    // nearest float posting weight gives posting score 0, which is not above the threshold,
    // so both are lost with label postings. (the scaled term scores of doc 3 are integers
    // already, so rounding them up does not help)
    set_tensor(3, {{"a", 1.00000001}, {"b", 1.0}});
    set_tensor(6, {{"a", 1e-46}});
    _attr->commit();
    auto                  query = make_value(spec({{"a", 1}, {"b", -1}}));
    std::vector<uint32_t> expect = {3, 4, 6, 8};
    std::vector<uint32_t> expect_postings = {4, 8};
    auto                  bp = make_blueprint(100, 0.0, *query);
    EXPECT_EQ(label_postings() ? expect_postings : expect, docids(find_matches(*bp, true)));
    bp = make_blueprint(100, 0.0, *query);
    EXPECT_EQ(expect, docids(find_matches(*bp, false)));
}

TEST_P(SparseTensorWandTest, huge_query_weights_are_handled) {
    if (cell_type() != CellType::DOUBLE) {
        GTEST_SKIP() << "query cells must be double to be huge";
    }
    // the sum of the scores (4 * 4e307 + 1 * 1e308) overflows
    auto query = make_value(spec({{"a", 4e307}, {"c", 1e308}}));
    auto bp = make_blueprint(100, 9e307, *query);
    Hits expect = {{2, 1e308}, {4, 4 * 4e307}, {5, 1e308}};
    // with label postings, query weights are capped to the max float value,
    // which is not enough to pass the threshold in the posting check.
    EXPECT_EQ(label_postings() ? Hits() : expect, find_matches(*bp, true));
    bp = make_blueprint(100, 9e307, *query);
    EXPECT_EQ(expect, find_matches(*bp, false));
}

TEST_P(SparseTensorWandTest, tiny_query_weights_are_handled) {
    if (cell_type() != CellType::DOUBLE) {
        GTEST_SKIP() << "query cells must be double to be tiny";
    }
    std::vector<uint32_t> expect = {4, 5};
    // the smallest normal float is about 1.2e-38
    auto query = make_value(spec({{"a", 1e-37}, {"b", 1e-37}, {"c", 3e-37}}));
    auto bp = make_blueprint(100, 3.5e-37, *query);
    EXPECT_EQ(expect, docids(find_matches(*bp, true)));
    bp = make_blueprint(100, 3.5e-37, *query);
    EXPECT_EQ(expect, docids(find_matches(*bp, false)));
    // with label postings, query weights are converted to float, and these become 0,
    // which is not enough to pass the threshold in the posting check.
    query = make_value(spec({{"a", 1e-300}, {"b", 1e-300}, {"c", 3e-300}}));
    bp = make_blueprint(100, 3.5e-300, *query);
    EXPECT_EQ(label_postings() ? std::vector<uint32_t>() : expect, docids(find_matches(*bp, true)));
    bp = make_blueprint(100, 3.5e-300, *query);
    EXPECT_EQ(expect, docids(find_matches(*bp, false)));
}

TEST_P(SparseTensorWandTest, query_tensor_type_must_match_attribute_type) {
    auto other_dim = make_value(TensorSpec("tensor(y{})").add({{"y", "a"}}, 1));
    EXPECT_THROW(SparseTensorWandBlueprint::validate(*_attr, *other_dim, 0.0), IllegalArgumentException);
    std::string other_cell_type = (cell_type() == CellType::DOUBLE) ? "tensor<float>(x{})" : "tensor(x{})";
    auto        other_cells = make_value(TensorSpec(other_cell_type).add({{"x", "a"}}, 1));
    EXPECT_THROW(SparseTensorWandBlueprint::validate(*_attr, *other_cells, 0.0), IllegalArgumentException);
    EXPECT_NO_THROW(SparseTensorWandBlueprint::validate(*_attr, *_query_tensor, 0.0));
}

INSTANTIATE_TEST_SUITE_P(
    , SparseTensorWandTest,
    ::testing::Values(TestParam{"tensor(x{})", false}, TestParam{"tensor<float>(x{})", false},
                      TestParam{"tensor<bfloat16>(x{})", false}, TestParam{"tensor<int8>(x{})", false},
                      TestParam{"tensor(x{})", true}, TestParam{"tensor<float>(x{})", true},
                      TestParam{"tensor<bfloat16>(x{})", true}, TestParam{"tensor<int8>(x{})", true},
                      TestParam{"tensor(x{})", true, true}, TestParam{"tensor<float>(x{})", true, true},
                      TestParam{"tensor<bfloat16>(x{})", true, true}, TestParam{"tensor<int8>(x{})", true, true},
                      TestParam{"tensor(x{})", false, true}, TestParam{"tensor<float>(x{})", false, true},
                      TestParam{"tensor<bfloat16>(x{})", false, true}, TestParam{"tensor<int8>(x{})", false, true}),
    [](const auto& param_info) {
        std::string name;
        for (char c : std::string(param_info.param.type_spec)) {
            if (std::isalnum(static_cast<unsigned char>(c))) {
                name.push_back(c);
            }
        }
        return name + (param_info.param.fast_search ? "_fast_search" : "") +
               (param_info.param.label_postings ? "_label_postings" : "");
    });

AttributeVector::SP make_attribute(const std::string& type_spec) {
    Config cfg(BasicType::TENSOR, CollectionType::SINGLE);
    cfg.setTensorType(ValueType::from_spec(type_spec));
    return AttributeFactory::createAttribute("field", cfg);
}

void expect_invalid_attribute(const AttributeVector& attr, const std::string& query_type_spec) {
    auto query = make_value(TensorSpec(query_type_spec));
    EXPECT_THROW(SparseTensorWandBlueprint::validate(attr, *query, 0.0), IllegalArgumentException);
}

TEST(SparseTensorWandValidateTest, attribute_must_be_sparse_tensor_with_one_mapped_dimension) {
    Config int_cfg(BasicType::INT32, CollectionType::SINGLE);
    expect_invalid_attribute(*AttributeFactory::createAttribute("field", int_cfg), "tensor(x{})");
    expect_invalid_attribute(*make_attribute("tensor(x[3])"), "tensor(x[3])");
    expect_invalid_attribute(*make_attribute("tensor(x{},y[3])"), "tensor(x{},y[3])");
    expect_invalid_attribute(*make_attribute("tensor(x{},y{})"), "tensor(x{},y{})");
    auto query = make_value(TensorSpec("tensor(x{})"));
    EXPECT_NO_THROW(SparseTensorWandBlueprint::validate(*make_attribute("tensor(x{})"), *query, 0.0));
}

} // namespace

GTEST_MAIN_RUN_ALL_TESTS()
