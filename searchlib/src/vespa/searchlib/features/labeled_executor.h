// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "bm25_utils.h"

#include <vespa/eval/eval/value.h>
#include <vespa/searchlib/fef/featureexecutor.h>
#include <vespa/searchlib/fef/handle.h>
#include <vespa/vespalib/stllike/hash_map.h>
#include <vespa/vespalib/util/shared_string_repo.h>

#include <array>
#include <optional>
#include <variant>
#include <vector>

namespace search::fef {
class TermFieldMatchData;
}

namespace search::features {

/**
 * Executor for the 'labeled' rank feature. Each entry is one (labeled query term, field) combination,
 * with its sparse tensor address prepared by the blueprint (all dimensions except the element dimension,
 * which is filled in per document). Values for entries mapping to the same address are combined.
 */
class LabeledExecutor : public fef::FeatureExecutor {
public:
    // at most 4 label dimensions, one field dimension and one element dimension
    static constexpr size_t max_dims = 6;
    using Address = std::array<vespalib::string_id, max_dims>;

    enum class Variant { BM25, ITEM };

    struct Entry {
        Address              address;
        Bm25Utils::QueryTerm term;           // idf is only used by the bm25 variant
        uint32_t             bm25_scorer;    // index into bm25 scorers (bm25 variant only)
        bool                 no_element_ids; // the match data has no element ids: skip plain matches (item variant)
    };

    struct Setup {
        Variant                             variant;
        size_t                              num_dims;
        std::optional<size_t>               elem_pos; // position of the element dimension in the address
        std::vector<Entry>                  entries;
        std::vector<Bm25Utils::TermScorer>  bm25_scorers; // per field (element length with an element dimension)
        vespalib::SharedStringRepo::Handles handles;      // keeps the label and field name ids in addresses alive
        Setup();
        Setup(Setup&&) noexcept;
        ~Setup();
    };

private:
    struct AddressHash {
        size_t operator()(const Address& address) const noexcept {
            size_t h = 0;
            for (const auto& id : address) {
                h = h * 31 + id.hash();
            }
            return h;
        }
    };
    // Plain matches set 'matched' (counting 1.0 however many terms match); scores (bm25 scores, or raw
    // scores in the item variant) are summed.
    struct Cell {
        double sum = 0.0;
        bool   matched = false;
        double value() const noexcept { return sum + (matched ? 1.0 : 0.0); }
    };
    struct BuildCells;
    friend struct BuildCells;

    Variant                                        _variant;
    size_t                                         _num_dims;
    std::optional<size_t>                          _elem_pos;
    std::vector<Entry>                             _entries;
    std::vector<Bm25Utils::TermScorer>             _bm25_scorers;
    vespalib::SharedStringRepo::Handles            _handles;
    vespalib::SharedStringRepo::Handles            _element_handles; // element ids in the cells of this document
    vespalib::hash_map<Address, Cell, AddressHash> _cells;
    vespalib::StringIdVector                       _view_labels;
    std::variant<std::monostate, std::vector<double>, std::vector<float>, std::vector<vespalib::BFloat16>,
                 std::vector<vespalib::eval::Int8Float>>
                                           _view_cells;
    const vespalib::eval::Value&           _empty_output;
    std::unique_ptr<vespalib::eval::Value> _output;

    Cell& cell(const Entry& entry, uint32_t element);
    void execute_item(const Entry& entry);
    void execute_bm25(const Entry& entry);
    double bm25_score(const Entry& entry, uint32_t num_occs, uint32_t length) const noexcept;

public:
    LabeledExecutor(Setup setup, const vespalib::eval::Value& empty_output);
    ~LabeledExecutor() override;
    void handle_bind_match_data(const fef::MatchData& match_data) override;
    void execute(uint32_t doc_id) override;
};

} // namespace search::features
