// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "searchiterator.h"

#include <memory>

namespace search::fef {
class TermFieldMatchData;
}
namespace search::tensor {
class ITensorAttribute;
}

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
    static std::unique_ptr<SearchIterator> create_scan(bool strict, fef::TermFieldMatchData& tfmd,
                                                       bool                            field_is_filter,
                                                       const tensor::ITensorAttribute& attr_tensor,
                                                       const SparseTensorDotProduct&   dot_product);
};

} // namespace search::queryeval
