// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "queryterm.h"

#include <string>
#include <utility>
#include <vector>

namespace search::streaming {

/*
 * Sparse tensor dot product query node for streaming search.
 *
 * The query holds a set of labels with weights. A document field matches when its tensor
 * has at least one of the labels, and the score is the dot product between the field
 * tensor and the labels with their weights. The score is added per field by the field
 * searchers, and set as raw score per field when unpacking.
 */
class SparseTensorDotProductQueryNode : public QueryTerm {
public:
    using Labels = std::vector<std::pair<std::string, double>>;

private:
    Labels _labels;
    // Score per field id. A non-empty vector also indicates a match for this query node.
    std::vector<std::pair<uint32_t, double>> _field_scores;

public:
    using QueryTerm::unpack_match_data;
    SparseTensorDotProductQueryNode(std::unique_ptr<QueryNodeResultBase> resultBase, string field_name, Labels labels,
                                    int32_t unique_id, search::query::Weight weight);
    SparseTensorDotProductQueryNode(const SparseTensorDotProductQueryNode&) = delete;
    SparseTensorDotProductQueryNode& operator=(const SparseTensorDotProductQueryNode&) = delete;
    SparseTensorDotProductQueryNode(SparseTensorDotProductQueryNode&&) = delete;
    SparseTensorDotProductQueryNode& operator=(SparseTensorDotProductQueryNode&&) = delete;
    ~SparseTensorDotProductQueryNode() override;
    bool evaluate() override;
    void reset() override;
    SparseTensorDotProductQueryNode* as_sparse_tensor_dot_product_query_node() noexcept override;
    // The labels with weights, without duplicates (the last weight given for a label is used).
    const Labels& get_labels() const noexcept { return _labels; }
    void add_field_score(uint32_t field_id, double score) { _field_scores.emplace_back(field_id, score); }
    const std::vector<std::pair<uint32_t, double>>& get_field_scores() const { return _field_scores; }
    void unpack_match_data(uint32_t docid, const fef::ITermData& td, fef::MatchData& match_data,
                           const fef::IIndexEnvironment& index_env, search::common::ElementIds element_ids) override;
};

} // namespace search::streaming
