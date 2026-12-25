// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "sparse_tensor_dot_product_query_node.h"

#include <vespa/check_require.h>
#include <vespa/searchlib/fef/itermdata.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/queryeval/sparse_tensor_dot_product_search.h>

#include <algorithm>

using search::common::ElementIds;
using search::queryeval::SparseTensorDotProductSearch;

namespace search::streaming {

SparseTensorDotProductQueryNode::SparseTensorDotProductQueryNode(std::unique_ptr<QueryNodeResultBase> resultBase,
                                                                 string field_name, Labels labels, int32_t unique_id,
                                                                 search::query::Weight weight)
    : QueryTerm(std::move(resultBase), "", std::move(field_name), Type::SPARSE_TENSOR_DOT_PRODUCT, Normalizing::NONE),
      _labels(SparseTensorDotProductSearch::remove_duplicates(labels)),
      _field_scores() {
    setUniqueId(unique_id);
    setWeight(weight);
}

SparseTensorDotProductQueryNode::~SparseTensorDotProductQueryNode() = default;

bool SparseTensorDotProductQueryNode::evaluate() {
    return !_field_scores.empty();
}

void SparseTensorDotProductQueryNode::reset() {
    _field_scores.clear();
}

SparseTensorDotProductQueryNode* SparseTensorDotProductQueryNode::as_sparse_tensor_dot_product_query_node() noexcept {
    return this;
}

void SparseTensorDotProductQueryNode::unpack_match_data(uint32_t docid, const fef::ITermData& td,
                                                        fef::MatchData& match_data, const fef::IIndexEnvironment&,
                                                        ElementIds) {
    auto num_fields = td.numFields();
    for (uint32_t field_idx = 0; field_idx < num_fields; ++field_idx) {
        auto& tfd = td.field(field_idx);
        auto  field_id = tfd.getFieldId();
        auto  itr = std::ranges::find(_field_scores, field_id, &std::pair<uint32_t, double>::first);
        if (itr != _field_scores.end()) {
            auto tmd = match_data.resolveTermField(tfd.getHandle());
            CHECK(tmd != nullptr);
            tmd->setRawScore(docid, itr->second);
        }
    }
}

} // namespace search::streaming
