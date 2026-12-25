// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "sparse_tensor_field_searcher.h"

#include <vespa/document/datatype/tensor_data_type.h>
#include <vespa/document/fieldvalue/tensorfieldvalue.h>
#include <vespa/eval/eval/value.h>
#include <vespa/searchlib/fef/iqueryenvironment.h>
#include <vespa/searchlib/fef/query_value.h>
#include <vespa/searchlib/queryeval/sparse_tensor_dot_product_search.h>
#include <vespa/vespalib/util/issue.h>

using search::fef::QueryValue;
using search::queryeval::SparseTensorDotProductSearch;
using search::queryeval::SparseTensorWandSearch;
using search::streaming::SparseTensorDotProductQueryNode;
using search::streaming::SparseTensorWandQueryNode;
using vespalib::eval::ValueType;

namespace vsm {

SparseTensorFieldSearcher::WandNode::WandNode(SparseTensorWandQueryNode*   node_in,
                                              const vespalib::eval::Value& query_tensor)
    : node(node_in), dot_product(query_tensor) {
}

SparseTensorFieldSearcher::WandNode::~WandNode() = default;

SparseTensorFieldSearcher::DotProductNode::DotProductNode(SparseTensorDotProductQueryNode*       node_in,
                                                          std::unique_ptr<vespalib::eval::Value> query_tensor_in)
    : node(node_in), query_tensor(std::move(query_tensor_in)), dot_product(*query_tensor) {
}

SparseTensorFieldSearcher::DotProductNode::~DotProductNode() = default;

SparseTensorFieldSearcher::SparseTensorFieldSearcher(FieldIdT fid)
    : FieldSearcher(fid), _wand_nodes(), _dot_product_nodes() {
}

SparseTensorFieldSearcher::~SparseTensorFieldSearcher() = default;

std::unique_ptr<FieldSearcher> SparseTensorFieldSearcher::duplicate() const {
    return std::make_unique<SparseTensorFieldSearcher>(field());
}

void SparseTensorFieldSearcher::prepare_wand_node(SparseTensorWandQueryNode& node, const ValueType& field_type,
                                                  search::fef::IQueryEnvironment& query_env) {
    auto query_value = QueryValue::from_config(node.get_query_tensor_name(), query_env.getIndexEnvironment());
    query_value.prepare_shared_state(query_env, query_env.getObjectStore());
    const auto* tensor_value = query_value.lookup_value(query_env.getObjectStore());
    if (tensor_value == nullptr) {
        vespalib::Issue::report("Could not find query tensor for SparseTensorWandQueryNode(%s, %s)",
                                node.index().c_str(), node.get_query_tensor_name().c_str());
        return;
    }
    if (tensor_value->type() != field_type) {
        vespalib::Issue::report("SparseTensorWandQueryNode(%s, %s): Field tensor type (%s) and query tensor "
                                "type (%s) differ",
                                node.index().c_str(), node.get_query_tensor_name().c_str(),
                                field_type.to_spec().c_str(), tensor_value->type().to_spec().c_str());
        return;
    }
    _wand_nodes.push_back(std::make_unique<WandNode>(&node, *tensor_value));
}

void SparseTensorFieldSearcher::prepare_dot_product_node(SparseTensorDotProductQueryNode& node,
                                                         const ValueType&                 field_type) {
    if (node.get_labels().empty()) {
        return;
    }
    auto query_tensor = SparseTensorDotProductSearch::make_query_tensor(field_type, node.get_labels());
    _dot_product_nodes.push_back(std::make_unique<DotProductNode>(&node, std::move(query_tensor)));
}

void SparseTensorFieldSearcher::prepare(search::streaming::QueryTermList& qtl, const SharedSearcherBuf& buf,
                                        const vsm::FieldPathMapT&       field_paths,
                                        search::fef::IQueryEnvironment& query_env) {
    FieldSearcher::prepare(qtl, buf, field_paths, query_env);
    _wand_nodes.clear();
    _dot_product_nodes.clear();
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
        if (auto* wand_term = term->as_sparse_tensor_wand_query_node()) {
            prepare_wand_node(*wand_term, field_type, query_env);
        } else if (auto* dp_term = term->as_sparse_tensor_dot_product_query_node()) {
            prepare_dot_product_node(*dp_term, field_type);
        } else {
            vespalib::Issue::report("Query term (%s) searching field %u is neither a SparseTensorWandQueryNode nor "
                                    "a SparseTensorDotProductQueryNode",
                                    term->getClassName().c_str(), field());
        }
    }
}

void SparseTensorFieldSearcher::onValue(const document::FieldValue& fv) {
    if (fv.isA(document::FieldValue::Type::TENSOR)) {
        const auto* tfv = dynamic_cast<const document::TensorFieldValue*>(&fv);
        if (tfv && tfv->getAsTensorPtr()) {
            const auto& tensor = *tfv->getAsTensorPtr();
            for (auto& elem : _wand_nodes) {
                double score = elem->dot_product.eval(tensor);
                if (score > elem->node->get_min_score()) {
                    elem->node->add_field_score(field(), score);
                }
            }
            for (auto& elem : _dot_product_nodes) {
                auto score = elem->dot_product.eval_if_match(tensor);
                if (score.has_value()) {
                    elem->node->add_field_score(field(), score.value());
                }
            }
        }
    }
}

} // namespace vsm
