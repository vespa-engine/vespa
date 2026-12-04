// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "sparse_tensor_dot_product_blueprint.h"

#include "dot_product_search.h"
#include "emptysearch.h"
#include "flow_tuning.h"
#include "sparse_tensor_dot_product_search.h"
#include "sparse_tensor_wand_search.h"

#include <vespa/check_require.h>
#include <vespa/eval/eval/value.h>
#include <vespa/searchcommon/attribute/iattributevector.h>
#include <vespa/searchlib/attribute/i_docid_with_float_weight_posting_store.h>
#include <vespa/searchlib/fef/termfieldmatchdataarray.h>
#include <vespa/searchlib/tensor/i_tensor_attribute.h>
#include <vespa/vespalib/objects/objectvisitor.h>
#include <vespa/vespalib/util/exceptions.h>
#include <vespa/vespalib/util/stringfmt.h>

#include <algorithm>

using vespalib::IllegalArgumentException;
using vespalib::make_string;

namespace search::queryeval {

SparseTensorDotProductBlueprint::SparseTensorDotProductBlueprint(const FieldSpec&                field,
                                                                 const tensor::ITensorAttribute& attr_tensor,
                                                                 const Labels&                   labels)
    : ComplexLeafBlueprint(field),
      _attr_tensor(attr_tensor),
      _labels(SparseTensorDotProductSearch::remove_duplicates(labels)),
      _posting_store(nullptr),
      _posting_refs(),
      _query_weights(),
      _query_tensor(),
      _dot_product() {
    const auto* posting_store = attr_tensor.label_posting_store();
    if (posting_store != nullptr && posting_store->has_always_btree_iterator()) {
        _posting_store = posting_store;
        auto     snapshot = posting_store->get_dictionary_snapshot();
        uint64_t posting_sizes = 0;
        for (const auto& [label, weight] : _labels) {
            auto result = posting_store->lookup(label, snapshot);
            if (result.posting_idx.valid()) {
                _posting_refs.push_back(result.posting_idx);
                _query_weights.push_back(weight);
                posting_sizes += result.posting_size;
            }
        }
        uint32_t est_hits = std::min(posting_sizes, static_cast<uint64_t>(_attr_tensor.get_num_docs()));
        setEstimate(HitEstimate(est_hits, est_hits == 0));
    } else {
        _query_tensor = SparseTensorDotProductSearch::make_query_tensor(_attr_tensor.getTensorType(), _labels);
        _dot_product = std::make_unique<SparseTensorDotProduct>(*_query_tensor);
        uint32_t est_hits = _attr_tensor.get_num_docs();
        setEstimate(HitEstimate(est_hits, _labels.empty() || est_hits == 0));
    }
}

SparseTensorDotProductBlueprint::~SparseTensorDotProductBlueprint() = default;

const tensor::ITensorAttribute& SparseTensorDotProductBlueprint::validate(const attribute::IAttributeVector& attr) {
    const tensor::ITensorAttribute* attr_tensor = attr.asTensorAttribute();
    if (attr_tensor == nullptr) {
        throw IllegalArgumentException("Attribute is not a tensor");
    }
    const auto& at_type = attr_tensor->getTensorType();
    if (!SparseTensorWandSearch::is_supported_type(at_type)) {
        throw IllegalArgumentException(
            make_string("Attribute tensor type (%s) is not a sparse tensor with one mapped dimension",
                        at_type.to_spec().c_str()));
    }
    if (!attr_tensor->supports_get_serialized_tensor_ref() && !attr_tensor->supports_get_tensor_ref()) {
        throw IllegalArgumentException(make_string("Attribute tensor type (%s) does not support access by reference",
                                                   at_type.to_spec().c_str()));
    }
    return *attr_tensor;
}

double SparseTensorDotProductBlueprint::sort(InFlow in_flow) {
    // the iterator over the posting lists is always strict (like DotProductBlueprint)
    resolve_strict(in_flow, uses_postings());
    return abs_cost();
}

FlowStats SparseTensorDotProductBlueprint::calculate_flow_stats(uint32_t docid_limit) const {
    if (uses_postings()) {
        double est = abs_to_rel_est(getState().estimate().estHits, docid_limit);
        double strict_cost = flow::btree_strict_cost(est) + flow::heap_cost(est, _posting_refs.size());
        return {est, flow::non_strict_cost_of_strict_iterator(est, strict_cost), strict_cost};
    }
    return default_flow_stats(docid_limit, getState().estimate().estHits, 0);
}

std::unique_ptr<SearchIterator>
SparseTensorDotProductBlueprint::createLeafSearch(const search::fef::TermFieldMatchDataArray& tfmda) const {
    CHECK(tfmda.size() == 1);
    fef::TermFieldMatchData& tfmd = *tfmda[0]; // always search in only one field
    bool                     field_is_filter = getState().fields()[0].isFilter();
    if (_posting_store != nullptr) {
        if (_posting_refs.empty()) {
            return std::make_unique<EmptySearch>();
        }
        std::vector<DocidWithFloatWeightIterator> postings;
        postings.reserve(_posting_refs.size());
        for (auto ref : _posting_refs) {
            postings.push_back(_posting_store->create(ref));
        }
        return DotProductSearch::create(tfmd, field_is_filter, _query_weights, std::move(postings));
    }
    if (_labels.empty()) {
        return std::make_unique<EmptySearch>();
    }
    return SparseTensorDotProductSearch::create_scan(strict(), tfmd, field_is_filter, _attr_tensor, *_dot_product);
}

void SparseTensorDotProductBlueprint::visitMembers(vespalib::ObjectVisitor& visitor) const {
    ComplexLeafBlueprint::visitMembers(visitor);
    visitor.visitString("attribute_tensor", _attr_tensor.getTensorType().to_spec());
    visitor.visitInt("num_labels", _labels.size());
    visitor.visitBool("uses_postings", uses_postings());
}

} // namespace search::queryeval
