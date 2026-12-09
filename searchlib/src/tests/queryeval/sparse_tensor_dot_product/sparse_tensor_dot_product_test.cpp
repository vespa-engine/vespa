// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/eval/eval/fast_value.h>
#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/searchcommon/attribute/config.h>
#include <vespa/searchlib/attribute/attributefactory.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/queryeval/executeinfo.h>
#include <vespa/searchlib/queryeval/sparse_tensor_dot_product_blueprint.h>
#include <vespa/searchlib/tensor/direct_tensor_attribute.h>
#include <vespa/searchlib/tensor/direct_tensor_posting_attribute.h>
#include <vespa/searchlib/tensor/serialized_fast_value_attribute.h>
#include <vespa/searchlib/tensor/serialized_tensor_posting_attribute.h>
#include <vespa/searchlib/tensor/tensor_attribute.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/exceptions.h>

using search::AttributeFactory;
using search::AttributeVector;
using search::attribute::BasicType;
using search::attribute::CollectionType;
using search::attribute::Config;
using search::fef::MatchData;
using search::fef::TermFieldMatchData;
using search::queryeval::Blueprint;
using search::queryeval::ExecuteInfo;
using search::queryeval::FieldSpec;
using search::queryeval::SparseTensorDotProductBlueprint;
using search::tensor::DirectTensorAttribute;
using search::tensor::DirectTensorPostingAttribute;
using search::tensor::SerializedFastValueAttribute;
using search::tensor::SerializedTensorPostingAttribute;
using search::tensor::TensorAttribute;
using vespalib::IllegalArgumentException;
using vespalib::eval::FastValueBuilderFactory;
using vespalib::eval::TensorSpec;
using vespalib::eval::Value;
using vespalib::eval::ValueType;

using Labels = SparseTensorDotProductBlueprint::Labels;

namespace {

constexpr uint32_t docid_limit = 10;

struct Hit {
    uint32_t docid;
    double   score;
    bool operator==(const Hit& rhs) const noexcept { return docid == rhs.docid && score == rhs.score; }
};

std::ostream& operator<<(std::ostream& os, const Hit& hit) {
    return os << "{" << hit.docid << ", " << hit.score << "}";
}

using Hits = std::vector<Hit>;

std::unique_ptr<Value> make_value(const TensorSpec& spec) {
    return vespalib::eval::value_from_spec(spec, FastValueBuilderFactory::get());
}

struct TestParam {
    const char* type_spec;
    bool        fast_search;
    bool        label_postings;
};

std::ostream& operator<<(std::ostream& os, const TestParam& param) {
    return os << param.type_spec << (param.fast_search ? " fast-search" : "")
              << (param.label_postings ? " label-postings" : "");
}

// All query weights and document cells are exact in every cell type, and so are the dot products.
const Labels query_labels = {{"a", 0.5}, {"b", 1.0}, {"c", -3.0}, {"z", 7.0}};

class SparseTensorDotProductTest : public ::testing::TestWithParam<TestParam> {
protected:
    std::string                      _type_spec;
    std::shared_ptr<TensorAttribute> _attr;

    SparseTensorDotProductTest() : _type_spec(GetParam().type_spec), _attr() {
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
        // query:               a:0.5, b:1, c:-3, z:7
        set_tensor(1, {{"a", 1}, {"b", 2}});  // 2.5
        set_tensor(2, {{"c", 1}});            // -3
        set_tensor(3, {{"d", 5}});            // no match
        set_tensor(4, {{"a", 4}});            // 2
        set_tensor(5, {{"b", 10}, {"c", 1}}); // 7
        // doc 6 has no tensor                // no match
        set_tensor(7, {{"a", -1}});           // -0.5
        set_tensor(8, {{"a", 2}, {"b", 1}});  // 2
        set_tensor(9, {{"a", 2}, {"b", -1}}); // 0 (still a match)
        _attr->commit();
    }
    ~SparseTensorDotProductTest() override;

    TensorSpec spec(const std::vector<std::pair<std::string, double>>& cells) const {
        TensorSpec result(_type_spec);
        for (const auto& [label, value] : cells) {
            result.add({{"x", label}}, value);
        }
        return result;
    }

    void set_tensor(uint32_t docid, const std::vector<std::pair<std::string, double>>& cells) {
        _attr->setTensor(docid, *make_value(spec(cells)));
    }

    std::unique_ptr<SparseTensorDotProductBlueprint> make_blueprint(const Labels& labels,
                                                                    bool          is_filter = false) const {
        const auto& attr_tensor = SparseTensorDotProductBlueprint::validate(*_attr);
        return std::make_unique<SparseTensorDotProductBlueprint>(FieldSpec("field", 0, 0, is_filter), attr_tensor,
                                                                 labels);
    }

    bool label_postings() const noexcept { return GetParam().label_postings; }

    static Hits find_matches(SparseTensorDotProductBlueprint& blueprint, bool strict) {
        blueprint.basic_plan(strict, docid_limit);
        blueprint.fetchPostings(ExecuteInfo::FULL);
        auto                md = MatchData::makeTestInstance(1, 1);
        TermFieldMatchData& tfmd = *md->resolveTermField(0);
        auto                itr = blueprint.createSearch(*md);
        if (!blueprint.getState().estimate().empty) { // empty search is always strict
            // the iterator over posting lists is always strict
            bool expect_strict = strict || blueprint.uses_postings();
            EXPECT_EQ(expect_strict, itr->is_strict() == vespalib::Trinary::True);
        }
        Hits hits;
        itr->initRange(1, docid_limit);
        for (uint32_t docid = 1; docid < docid_limit; ++docid) {
            if (itr->seek(docid)) {
                itr->unpack(docid);
                hits.push_back({docid, tfmd.getRawScore().value()});
            } else if (strict) {
                docid = itr->getDocId() - 1;
            }
        }
        return hits;
    }
};

SparseTensorDotProductTest::~SparseTensorDotProductTest() = default;

const Hits expected_hits = {{1, 2.5}, {2, -3.0}, {4, 2.0}, {5, 7.0}, {7, -0.5}, {8, 2.0}, {9, 0.0}};

TEST_P(SparseTensorDotProductTest, documents_with_any_query_label_match_with_dot_product_as_raw_score) {
    auto bp = make_blueprint(query_labels);
    EXPECT_EQ(label_postings(), bp->uses_postings());
    EXPECT_EQ(expected_hits, find_matches(*bp, true));
    bp = make_blueprint(query_labels);
    EXPECT_EQ(expected_hits, find_matches(*bp, false));
}

TEST_P(SparseTensorDotProductTest, last_weight_is_used_for_duplicate_labels) {
    Labels labels = {{"a", 100.0}, {"b", 1.0}, {"c", -3.0}, {"a", 0.5}};
    auto   bp = make_blueprint(labels);
    Labels expect_labels = {{"a", 0.5}, {"b", 1.0}, {"c", -3.0}};
    EXPECT_EQ(expect_labels, bp->get_labels());
    EXPECT_EQ(expected_hits, find_matches(*bp, true));
}

TEST_P(SparseTensorDotProductTest, no_documents_match_when_no_query_labels_are_present) {
    auto bp = make_blueprint({{"y", 1.0}, {"z", 2.0}});
    EXPECT_EQ(Hits(), find_matches(*bp, true));
    bp = make_blueprint({{"y", 1.0}, {"z", 2.0}});
    EXPECT_EQ(Hits(), find_matches(*bp, false));
    bp = make_blueprint({});
    EXPECT_TRUE(bp->getState().estimate().empty);
    EXPECT_EQ(Hits(), find_matches(*bp, true));
}

TEST_P(SparseTensorDotProductTest, estimate_is_empty_with_postings_when_no_query_labels_are_present) {
    auto bp = make_blueprint({{"y", 1.0}});
    EXPECT_EQ(label_postings(), bp->getState().estimate().empty);
    bp = make_blueprint(query_labels);
    EXPECT_FALSE(bp->getState().estimate().empty);
}

TEST_P(SparseTensorDotProductTest, raw_score_is_not_set_for_filter_field) {
    auto                bp = make_blueprint(query_labels, true);
    auto                md = MatchData::makeTestInstance(1, 1);
    TermFieldMatchData& tfmd = *md->resolveTermField(0);
    bp->basic_plan(true, docid_limit);
    bp->fetchPostings(ExecuteInfo::FULL);
    auto itr = bp->createSearch(*md);
    itr->initRange(1, docid_limit);
    tfmd.setRawScore(1, 42.0);
    EXPECT_TRUE(itr->seek(5));
    itr->unpack(5);
    EXPECT_EQ(5u, tfmd.getDocId());
    EXPECT_EQ(42.0, tfmd.getRawScore());
}

TEST_P(SparseTensorDotProductTest, many_query_labels_are_handled) {
    // more than 128 posting lists gives a different heap implementation in DotProductSearch
    std::vector<std::pair<std::string, double>> cells;
    Labels                                      labels;
    for (int i = 0; i < 150; ++i) {
        cells.emplace_back("m" + std::to_string(i), 1.0);
        labels.emplace_back("m" + std::to_string(i), 0.5);
    }
    set_tensor(3, cells);
    set_tensor(6, {{"m7", 2.0}, {"m100", -4.0}});
    _attr->commit();
    labels.insert(labels.end(), query_labels.begin(), query_labels.end());
    Hits expect = {{1, 2.5}, {2, -3.0}, {3, 75.0}, {4, 2.0}, {5, 7.0}, {6, -1.0}, {7, -0.5}, {8, 2.0}, {9, 0.0}};
    auto bp = make_blueprint(labels);
    EXPECT_EQ(expect, find_matches(*bp, true));
    bp = make_blueprint(labels);
    EXPECT_EQ(expect, find_matches(*bp, false));
}

INSTANTIATE_TEST_SUITE_P(
    , SparseTensorDotProductTest,
    ::testing::Values(TestParam{"tensor(x{})", false, false}, TestParam{"tensor<float>(x{})", false, false},
                      TestParam{"tensor<bfloat16>(x{})", false, false}, TestParam{"tensor<int8>(x{})", false, false},
                      TestParam{"tensor(x{})", true, false}, TestParam{"tensor<float>(x{})", true, false},
                      TestParam{"tensor<bfloat16>(x{})", true, false}, TestParam{"tensor<int8>(x{})", true, false},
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

TEST(SparseTensorDotProductValidateTest, attribute_must_be_sparse_tensor_with_one_mapped_dimension) {
    EXPECT_THROW(SparseTensorDotProductBlueprint::validate(*make_attribute("tensor(x[3])")),
                 IllegalArgumentException);
    EXPECT_THROW(SparseTensorDotProductBlueprint::validate(*make_attribute("tensor(x{},y{})")),
                 IllegalArgumentException);
    EXPECT_THROW(SparseTensorDotProductBlueprint::validate(*make_attribute("tensor(x{},y[2])")),
                 IllegalArgumentException);
    Config cfg(BasicType::INT32, CollectionType::SINGLE);
    EXPECT_THROW(SparseTensorDotProductBlueprint::validate(*AttributeFactory::createAttribute("int", cfg)),
                 IllegalArgumentException);
    EXPECT_NO_THROW(SparseTensorDotProductBlueprint::validate(*make_attribute("tensor<float>(x{})")));
}

} // namespace

GTEST_MAIN_RUN_ALL_TESTS()
