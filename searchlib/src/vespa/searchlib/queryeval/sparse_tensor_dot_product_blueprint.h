// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
#pragma once

#include "blueprint.h"

#include <vespa/vespalib/datastore/entryref.h>

#include <memory>
#include <string>
#include <utility>
#include <vector>

namespace search {
class IDocidWithFloatWeightPostingStore;
}
namespace search::attribute {
class IAttributeVector;
}
namespace search::tensor {
class ITensorAttribute;
}
namespace vespalib::eval {
struct Value;
}

namespace search::queryeval {

class SparseTensorDotProduct;

/**
 * Blueprint for the sparse tensor dot product operator.
 *
 * Matches the documents whose sparse tensor (with exactly one mapped dimension) has at
 * least one of the query labels, like the dot product operator does for the tokens of a
 * weighted set. The raw score is the dot product between the document tensor and the
 * query labels with their (double) weights.
 *
 * When the attribute has posting lists for its labels (see ITensorAttribute::label_posting_store),
 * DotProductSearch is used over these posting lists, and the score is calculated using the
 * posting weights (the document tensor cells converted to float). Otherwise all documents are
 * scanned, and the score is calculated from the document tensor.
 */
class SparseTensorDotProductBlueprint : public ComplexLeafBlueprint {
public:
    using Labels = std::vector<std::pair<std::string, double>>; // same as SparseTensorDotProductSearch::Labels

private:
    const tensor::ITensorAttribute&            _attr_tensor;
    Labels                                     _labels;        // without duplicates
    const IDocidWithFloatWeightPostingStore*   _posting_store; // only set when postings are used
    std::vector<vespalib::datastore::EntryRef> _posting_refs;
    std::vector<double>                        _query_weights; // query weight for each posting list
    std::unique_ptr<vespalib::eval::Value>     _query_tensor;  // only set when postings are not used
    std::unique_ptr<SparseTensorDotProduct>    _dot_product;   // only set when postings are not used

public:
    SparseTensorDotProductBlueprint(const FieldSpec& field, const tensor::ITensorAttribute& attr_tensor,
                                    const Labels& labels);
    SparseTensorDotProductBlueprint(const SparseTensorDotProductBlueprint&) = delete;
    SparseTensorDotProductBlueprint& operator=(const SparseTensorDotProductBlueprint&) = delete;
    ~SparseTensorDotProductBlueprint() override;

    /**
     * Checks that the attribute is a tensor attribute with a sparse tensor type with
     * exactly one mapped dimension, supporting access by reference.
     * Throws vespalib::IllegalArgumentException if not.
     */
    static const tensor::ITensorAttribute& validate(const attribute::IAttributeVector& attr);

    bool uses_postings() const noexcept { return _posting_store != nullptr; }
    const Labels& get_labels() const noexcept { return _labels; }

    double sort(InFlow in_flow) override;
    FlowStats calculate_flow_stats(uint32_t docid_limit) const override;
    std::unique_ptr<SearchIterator>
    createLeafSearch(const search::fef::TermFieldMatchDataArray& tfmda) const override;
    SearchIteratorUP createFilterSearchImpl(FilterConstraint constraint) const override {
        return create_default_filter(constraint);
    }
    void visitMembers(vespalib::ObjectVisitor& visitor) const override;
};

} // namespace search::queryeval
