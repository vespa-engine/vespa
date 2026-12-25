// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "searchiterator.h"

#include <memory>
#include <string>
#include <utility>
#include <vector>

namespace search::fef {
class TermFieldMatchData;
}
namespace search::tensor {
class ITensorAttribute;
}
namespace vespalib::eval {
struct Value;
class ValueType;
} // namespace vespalib::eval

namespace search::queryeval {

class SparseTensorDotProduct;

/**
 * Search iterator for the sparse tensor dot product operator when the tensor attribute
 * has no label posting lists: all documents are scanned, and the documents having at
 * least one of the query labels match. The raw score is the dot product between the
 * document tensor and the query labels with their weights.
 *
 * With label posting lists, DotProductSearch is used instead.
 */
class SparseTensorDotProductSearch {
public:
    using Labels = std::vector<std::pair<std::string, double>>;

    // Removes duplicate labels, keeping the order of first occurrence. The last weight given for a label is used.
    static Labels remove_duplicates(const Labels& labels);

    // Creates a query tensor with double cells and the mapped dimension of the given (field) tensor type.
    static std::unique_ptr<vespalib::eval::Value> make_query_tensor(const vespalib::eval::ValueType& field_type,
                                                                    const Labels&                    labels);

    static std::unique_ptr<SearchIterator> create_scan(bool strict, fef::TermFieldMatchData& tfmd,
                                                       bool                            field_is_filter,
                                                       const tensor::ITensorAttribute& attr_tensor,
                                                       const SparseTensorDotProduct&   dot_product);
};

} // namespace search::queryeval
