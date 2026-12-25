// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "fieldsearcher.h"

#include <vespa/searchlib/query/streaming/sparse_tensor_dot_product_query_node.h>
#include <vespa/searchlib/query/streaming/sparse_tensor_wand_query_node.h>
#include <vespa/searchlib/queryeval/sparse_tensor_wand_search.h>

namespace vsm {

/**
 * Class used to search the streamed values of a sparse tensor field (one mapped dimension)
 * with sparseTensorWand and sparseTensorDotProduct query terms. Both kinds of terms can
 * search the same field in the same query.
 *
 * sparseTensorWand: The dot product between the field value and the query tensor is added
 * to SparseTensorWandQueryNode instances searching this field when it exceeds the score
 * threshold of the node, which the node raises using a heap of the best scores of documents
 * that became hits.
 *
 * sparseTensorDotProduct: A field value matches a SparseTensorDotProductQueryNode when the
 * tensor has at least one of the query labels. The dot product between the field value and
 * the query labels with their weights is then added to the node as score for this field.
 */
class SparseTensorFieldSearcher : public FieldSearcher {
private:
    struct WandNode {
        search::streaming::SparseTensorWandQueryNode* node;
        search::queryeval::SparseTensorDotProduct     dot_product;
        WandNode(search::streaming::SparseTensorWandQueryNode* node_in, const vespalib::eval::Value& query_tensor);
        ~WandNode();
    };
    struct DotProductNode {
        search::streaming::SparseTensorDotProductQueryNode* node;
        std::unique_ptr<vespalib::eval::Value>              query_tensor;
        search::queryeval::SparseTensorDotProduct           dot_product;
        DotProductNode(search::streaming::SparseTensorDotProductQueryNode* node_in,
                       std::unique_ptr<vespalib::eval::Value>              query_tensor_in);
        ~DotProductNode();
    };
    std::vector<std::unique_ptr<WandNode>>       _wand_nodes;
    std::vector<std::unique_ptr<DotProductNode>> _dot_product_nodes;

    void prepare_wand_node(search::streaming::SparseTensorWandQueryNode& node,
                           const vespalib::eval::ValueType& field_type, search::fef::IQueryEnvironment& query_env);
    void prepare_dot_product_node(search::streaming::SparseTensorDotProductQueryNode& node,
                                  const vespalib::eval::ValueType&                    field_type);

public:
    explicit SparseTensorFieldSearcher(FieldIdT fid);
    ~SparseTensorFieldSearcher() override;

    std::unique_ptr<FieldSearcher> duplicate() const override;
    void prepare(search::streaming::QueryTermList& qtl, const SharedSearcherBuf& buf,
                 const vsm::FieldPathMapT& field_paths, search::fef::IQueryEnvironment& query_env) override;
    void onValue(const document::FieldValue& fv) override;
};

} // namespace vsm
