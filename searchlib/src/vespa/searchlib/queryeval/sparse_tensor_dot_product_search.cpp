// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "sparse_tensor_dot_product_search.h"

#include "sparse_tensor_wand_search.h"

#include <vespa/searchlib/fef/termfieldmatchdata.h>
#include <vespa/searchlib/tensor/i_tensor_attribute.h>
#include <vespa/searchlib/tensor/serialized_tensor_ref.h>

using search::tensor::ITensorAttribute;
using search::tensor::SerializedTensorRef;
using vespalib::eval::Value;

namespace search::queryeval {

namespace {

// Document tensor access by reference to a value (fast-rank attributes).
class TensorRefAccess {
    const ITensorAttribute& _attr;

public:
    explicit TensorRefAccess(const ITensorAttribute& attr) : _attr(attr) {}
    const Value& get(uint32_t docid) const { return _attr.get_tensor_ref(docid); }
};

// Document tensor access by reference to the serialized tensor in a tensor buffer store.
class SerializedTensorRefAccess {
    const ITensorAttribute& _attr;

public:
    explicit SerializedTensorRefAccess(const ITensorAttribute& attr) : _attr(attr) {}
    SerializedTensorRef get(uint32_t docid) const { return _attr.get_serialized_tensor_ref(docid); }
};

template <bool strict, typename DocAccess> class SparseTensorDotProductScanSearch final : public SearchIterator {
    fef::TermFieldMatchData&      _tfmd;
    DocAccess                     _doc_access;
    const SparseTensorDotProduct& _dot_product;
    const bool                    _unpack_score;
    double                        _last_score;

public:
    SparseTensorDotProductScanSearch(fef::TermFieldMatchData& tfmd, bool field_is_filter,
                                     const ITensorAttribute& attr_tensor, const SparseTensorDotProduct& dot_product)
        : _tfmd(tfmd),
          _doc_access(attr_tensor),
          _dot_product(dot_product),
          _unpack_score(!field_is_filter && !tfmd.isNotNeeded()),
          _last_score(0.0) {}

    void doSeek(uint32_t docid) override {
        while (__builtin_expect((docid < getEndId()), true)) {
            auto score = _dot_product.eval_if_match(_doc_access.get(docid));
            if (score.has_value()) {
                _last_score = score.value();
                setDocId(docid);
                return;
            }
            if constexpr (strict) {
                ++docid;
            } else {
                return;
            }
        }
        setAtEnd();
    }

    void doUnpack(uint32_t docid) override {
        if (_unpack_score) {
            _tfmd.setRawScore(docid, _last_score);
        } else {
            _tfmd.resetOnlyDocId(docid);
        }
    }

    Trinary is_strict() const override { return strict ? Trinary::True : Trinary::False; }
};

template <typename DocAccess>
std::unique_ptr<SearchIterator> create_scan_helper(bool strict, fef::TermFieldMatchData& tfmd, bool field_is_filter,
                                                   const ITensorAttribute&       attr_tensor,
                                                   const SparseTensorDotProduct& dot_product) {
    if (strict) {
        return std::make_unique<SparseTensorDotProductScanSearch<true, DocAccess>>(tfmd, field_is_filter, attr_tensor,
                                                                                   dot_product);
    }
    return std::make_unique<SparseTensorDotProductScanSearch<false, DocAccess>>(tfmd, field_is_filter, attr_tensor,
                                                                                dot_product);
}

} // namespace

std::unique_ptr<SearchIterator> SparseTensorDotProductSearch::create_scan(bool strict, fef::TermFieldMatchData& tfmd,
                                                                          bool                    field_is_filter,
                                                                          const ITensorAttribute& attr_tensor,
                                                                          const SparseTensorDotProduct& dot_product) {
    if (attr_tensor.supports_get_tensor_ref()) {
        return create_scan_helper<TensorRefAccess>(strict, tfmd, field_is_filter, attr_tensor, dot_product);
    }
    return create_scan_helper<SerializedTensorRefAccess>(strict, tfmd, field_is_filter, attr_tensor, dot_product);
}

} // namespace search::queryeval
