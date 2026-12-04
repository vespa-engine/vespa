// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "fieldsearcher.h"

#include <vespa/searchlib/query/streaming/sparse_tensor_dot_product_query_node.h>
#include <vespa/searchlib/queryeval/sparse_tensor_wand_search.h>

namespace vsm {

/**
 * Class used to perform sparse tensor dot product search over the streamed values of a tensor field.
 *
 * A field value matches a SparseTensorDotProductQueryNode searching this field when the tensor has
 * at least one of the query labels. The dot product between the field value and the query labels
 * with their weights is then added to the node as score for this field.
 */
class SparseTensorDotProductFieldSearcher : public FieldSearcher {
private:
    struct NodeAndDotProduct {
        search::streaming::SparseTensorDotProductQueryNode* node;
        std::unique_ptr<vespalib::eval::Value>              query_tensor;
        search::queryeval::SparseTensorDotProduct           dot_product;
        NodeAndDotProduct(search::streaming::SparseTensorDotProductQueryNode* node_in,
                          std::unique_ptr<vespalib::eval::Value>              query_tensor_in);
        ~NodeAndDotProduct();
    };
    std::vector<std::unique_ptr<NodeAndDotProduct>> _nodes;

public:
    explicit SparseTensorDotProductFieldSearcher(FieldIdT fid);
    ~SparseTensorDotProductFieldSearcher() override;

    std::unique_ptr<FieldSearcher> duplicate() const override;
    void prepare(search::streaming::QueryTermList& qtl, const SharedSearcherBuf& buf,
                 const vsm::FieldPathMapT& field_paths, search::fef::IQueryEnvironment& query_env) override;
    void onValue(const document::FieldValue& fv) override;
};

} // namespace vsm
