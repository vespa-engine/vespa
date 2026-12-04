// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "sparse_tensor_dot_product_field_searcher.h"

#include <vespa/document/datatype/tensor_data_type.h>
#include <vespa/document/fieldvalue/tensorfieldvalue.h>
#include <vespa/eval/eval/value.h>
#include <vespa/searchlib/queryeval/sparse_tensor_dot_product_search.h>
#include <vespa/vespalib/util/issue.h>

using search::queryeval::SparseTensorDotProductSearch;
using search::queryeval::SparseTensorWandSearch;
using search::streaming::SparseTensorDotProductQueryNode;

namespace vsm {

SparseTensorDotProductFieldSearcher::NodeAndDotProduct::NodeAndDotProduct(
    SparseTensorDotProductQueryNode* node_in, std::unique_ptr<vespalib::eval::Value> query_tensor_in)
    : node(node_in), query_tensor(std::move(query_tensor_in)), dot_product(*query_tensor) {
}

SparseTensorDotProductFieldSearcher::NodeAndDotProduct::~NodeAndDotProduct() = default;

SparseTensorDotProductFieldSearcher::SparseTensorDotProductFieldSearcher(FieldIdT fid)
    : FieldSearcher(fid), _nodes() {
}

SparseTensorDotProductFieldSearcher::~SparseTensorDotProductFieldSearcher() = default;

std::unique_ptr<FieldSearcher> SparseTensorDotProductFieldSearcher::duplicate() const {
    return std::make_unique<SparseTensorDotProductFieldSearcher>(field());
}

void SparseTensorDotProductFieldSearcher::prepare(search::streaming::QueryTermList& qtl, const SharedSearcherBuf& buf,
                                                  const vsm::FieldPathMapT&       field_paths,
                                                  search::fef::IQueryEnvironment& query_env) {
    FieldSearcher::prepare(qtl, buf, field_paths, query_env);
    _nodes.clear();
    const auto* tensor_data_type = field_paths[field()].back().getDataType().cast_tensor();
    if (tensor_data_type == nullptr) {
        vespalib::Issue::report("Data type for field %u is '%s', but expected it to be a tensor type", field(),
                                field_paths[field()].back().getDataType().toString().c_str());
        return;
    }
    const auto& field_type = tensor_data_type->getTensorType();
    if (!SparseTensorWandSearch::is_supported_type(field_type)) {
        vespalib::Issue::report("Tensor type for field %u is '%s', but expected it to be a sparse tensor with one "
                                "mapped dimension",
                                field(), field_type.to_spec().c_str());
        return;
    }
    for (auto term : qtl) {
        auto* dp_term = term->as_sparse_tensor_dot_product_query_node();
        if (dp_term == nullptr) {
            vespalib::Issue::report("Query term (%s) searching field %u is NOT a SparseTensorDotProductQueryNode",
                                    term->getClassName().c_str(), field());
            continue;
        }
        if (dp_term->get_labels().empty()) {
            continue;
        }
        auto query_tensor = SparseTensorDotProductSearch::make_query_tensor(field_type, dp_term->get_labels());
        _nodes.push_back(std::make_unique<NodeAndDotProduct>(dp_term, std::move(query_tensor)));
    }
}

void SparseTensorDotProductFieldSearcher::onValue(const document::FieldValue& fv) {
    if (fv.isA(document::FieldValue::Type::TENSOR)) {
        const auto* tfv = dynamic_cast<const document::TensorFieldValue*>(&fv);
        if (tfv && tfv->getAsTensorPtr()) {
            for (auto& elem : _nodes) {
                auto score = elem->dot_product.eval_if_match(*tfv->getAsTensorPtr());
                if (score.has_value()) {
                    elem->node->add_field_score(field(), score.value());
                }
            }
        }
    }
}

} // namespace vsm
