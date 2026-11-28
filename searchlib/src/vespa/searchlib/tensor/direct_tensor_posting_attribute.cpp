// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "direct_tensor_posting_attribute.h"

#include <vespa/check_require.h>
#include <vespa/eval/eval/value.h>
#include <vespa/eval/eval/value_type.h>
#include <vespa/searchcommon/attribute/config.h>
#include <vespa/vespalib/util/exceptions.h>
#include <vespa/vespalib/util/typify.h>

#include <vespa/searchlib/attribute/string_id_direct_posting_store_adapter.hpp>

#include <algorithm>
#include <cmath>
#include <limits>

using vespalib::IllegalArgumentException;
using vespalib::string_id;
using vespalib::typify_invoke;
using vespalib::datastore::EntryRef;
using vespalib::eval::TypedCells;
using vespalib::eval::TypifyCellType;

namespace search::tensor {

namespace {

const search::attribute::Config& check_config(const search::attribute::Config& cfg) {
    const auto& type = cfg.tensorType();
    if (!type.is_sparse() || type.count_mapped_dimensions() != 1) {
        throw IllegalArgumentException(
            "Tensor label postings require a sparse tensor type with exactly one mapped dimension, got tensor type " +
            type.to_spec());
    }
    return cfg;
}

// Convert a cell value to a posting weight.
// NaN is stored as 0; values of too big magnitude are capped to
// the biggest finite float value (of either sign).
float to_posting_weight(double value) noexcept {
    static constexpr float  limit = std::numeric_limits<float>::max();
    static constexpr double biggest = limit;
    if (std::isnan(value)) [[unlikely]] {
        return 0.0f;
    }
    if (value > biggest) [[unlikely]] {
        return limit;
    }
    if (value < -biggest) [[unlikely]] {
        return -limit;
    }
    return static_cast<float>(value);
}

struct ConvertCells {
    template <typename CT> static void invoke(TypedCells cells, std::vector<float>& dst) {
        auto src = cells.typify<CT>();
        dst.clear();
        for (auto cell : src) {
            dst.push_back(to_posting_weight(static_cast<double>(cell)));
        }
    }
};

} // namespace

DirectTensorPostingAttribute::DirectTensorPostingAttribute(std::string_view baseFileName, const Config& cfg)
    : DirectTensorAttribute(baseFileName, check_config(cfg)),
      _label_dictionary(),
      _posting_store(_label_dictionary, getStatus(), getConfig()),
      _posting_store_adapter(_posting_store, _label_dictionary, getConfig().getIsFilter()),
      _total_subspaces(0) {
    setup_memory_usage_empty();
}

DirectTensorPostingAttribute::~DirectTensorPostingAttribute() {
    _posting_store.disableFreeLists();
    _posting_store.disable_entry_hold_list();
    clear_all_postings();
}

void DirectTensorPostingAttribute::clear_all_postings() {
    _posting_store.clearBuilder();
    incGeneration(); // Force freeze
    _label_dictionary.clear_all_posting_lists([this](EntryRef posting_idx) { _posting_store.clear(posting_idx); });
    incGeneration(); // Force freeze
}

void DirectTensorPostingAttribute::collect_labels(EntryRef ref, std::vector<LabelWeight>& labels) const {
    labels.clear();
    const auto* tensor = _direct_store.get_tensor_ptr(ref);
    if (tensor == nullptr) {
        return;
    }
    std::vector<float> weights;
    auto               cells = tensor->cells();
    typify_invoke<1, TypifyCellType, ConvertCells>(cells.type, cells, weights);
    const auto& index = tensor->index();
    labels.reserve(index.size());
    auto view = index.create_view({});
    view->lookup({});
    string_id        label;
    string_id* const addr[1] = {&label};
    size_t           subspace = 0;
    while (view->next_result(addr, subspace)) {
        labels.emplace_back(label, weights[subspace]);
    }
    // labels are unique since there is exactly one mapped dimension and no indexed dimensions
    std::sort(labels.begin(), labels.end(), [](const auto& lhs, const auto& rhs) { return lhs.first < rhs.first; });
}

void DirectTensorPostingAttribute::add_to_posting_list(string_id label, DocId docid, float weight) {
    const LabelPostingStore::KeyDataType addition(docid, weight);
    _label_dictionary.update_posting_list(label, [this, &addition](EntryRef posting_idx) -> EntryRef {
        _posting_store.apply(posting_idx, &addition, &addition + 1, nullptr, nullptr);
        return posting_idx;
    });
}

void DirectTensorPostingAttribute::remove_from_posting_list(string_id label, DocId docid) {
    const uint32_t removal = docid;
    _label_dictionary.update_posting_list(label, [this, &removal](EntryRef posting_idx) -> EntryRef {
        _posting_store.apply(posting_idx, nullptr, nullptr, &removal, &removal + 1);
        return posting_idx;
    });
}

void DirectTensorPostingAttribute::on_tensor_ref_change(DocId docid, EntryRef old_ref, EntryRef new_ref) {
    std::vector<LabelWeight> old_labels;
    std::vector<LabelWeight> new_labels;
    collect_labels(old_ref, old_labels);
    collect_labels(new_ref, new_labels);
    _total_subspaces = _total_subspaces - old_labels.size() + new_labels.size();
    auto old_it = old_labels.begin();
    auto new_it = new_labels.begin();
    while (old_it != old_labels.end() || new_it != new_labels.end()) {
        if (new_it == new_labels.end() || (old_it != old_labels.end() && old_it->first < new_it->first)) {
            // label removed
            remove_from_posting_list(old_it->first, docid);
            ++old_it;
        } else if (old_it == old_labels.end() || new_it->first < old_it->first) {
            // label added
            add_to_posting_list(new_it->first, docid, new_it->second);
            ++new_it;
        } else {
            // label kept, update weight if changed
            if (old_it->second != new_it->second) {
                add_to_posting_list(new_it->first, docid, new_it->second);
            }
            ++old_it;
            ++new_it;
        }
    }
}

void DirectTensorPostingAttribute::rebuild_postings() {
    CHECK(_label_dictionary.size() == 0);
    uint32_t docid_limit = _refVector.size();
    (void)_posting_store.resizeBitVectors(docid_limit, docid_limit);
    // Count subspaces first, so the memory used for the entries below is exactly
    // what rebuild_transient_memory() reports.
    _total_subspaces = 0;
    for (uint32_t docid = 0; docid < docid_limit; ++docid) {
        _total_subspaces += _direct_store.get_counts(_refVector[docid].load_relaxed()).subspaces;
    }
    // Collect (label, posting) pairs
    std::vector<RebuildEntry> entries;
    entries.reserve(_total_subspaces);
    std::vector<LabelWeight> labels;
    for (uint32_t docid = 0; docid < docid_limit; ++docid) {
        collect_labels(_refVector[docid].load_relaxed(), labels);
        for (const auto& [label, weight] : labels) {
            entries.emplace_back(label, LabelPostingStore::KeyDataType(docid, weight));
        }
    }
    // Sort in place on (label, docid); each docid is unique per label.
    std::sort(entries.begin(), entries.end(), [](const auto& lhs, const auto& rhs) {
        return (lhs.first < rhs.first) || ((lhs.first == rhs.first) && (lhs.second._key < rhs.second._key));
    });
    std::vector<LabelPostingStore::KeyDataType> additions;
    for (auto it = entries.begin(); it != entries.end();) {
        auto label = it->first;
        additions.clear();
        for (; it != entries.end() && it->first == label; ++it) {
            additions.push_back(it->second);
        }
        _label_dictionary.update_posting_list(label, [this, &additions](EntryRef posting_idx) -> EntryRef {
            _posting_store.apply(posting_idx, additions.data(), additions.data() + additions.size(), nullptr,
                                 nullptr);
            return posting_idx;
        });
    }
}

bool DirectTensorPostingAttribute::onLoad(vespalib::Executor* executor) {
    if (!DirectTensorAttribute::onLoad(executor)) {
        return false;
    }
    rebuild_postings();
    commit(CommitParam::UpdateStats::FORCE);
    // The loader computed the size on disk factor before the postings were rebuilt.
    set_memory_usage_at_save_start(getStatus().get_used_minus_dead_and_onhold());
    set_size_on_disk(size_on_disk());
    return true;
}

bool DirectTensorPostingAttribute::addDoc(DocId& docId) {
    bool result = DirectTensorAttribute::addDoc(docId);
    if (_posting_store.resizeBitVectors(_refVector.size(), _refVector.capacity())) {
        incGeneration();
    }
    return result;
}

void DirectTensorPostingAttribute::onShrinkLidSpace() {
    DirectTensorAttribute::onShrinkLidSpace();
    uint32_t committed_doc_id_limit = getCommittedDocIdLimit();
    (void)_posting_store.resizeBitVectors(committed_doc_id_limit, committed_doc_id_limit);
}

void DirectTensorPostingAttribute::onCommit() {
    DirectTensorAttribute::onCommit();
    const auto& compaction_strategy = getConfig().getCompactionStrategy();
    if (_label_dictionary.consider_compact()) {
        incGeneration();
        updateStat(CommitParam::UpdateStats::FORCE);
    }
    if (_posting_store.consider_compact_worst_btree_nodes(compaction_strategy)) {
        incGeneration();
        updateStat(CommitParam::UpdateStats::FORCE);
    }
    if (_posting_store.consider_compact_worst_buffers(compaction_strategy)) {
        incGeneration();
        updateStat(CommitParam::UpdateStats::FORCE);
    }
}

vespalib::MemoryUsage DirectTensorPostingAttribute::update_stat() {
    auto        total = DirectTensorAttribute::update_stat();
    const auto& compaction_strategy = getConfig().getCompactionStrategy();
    total.merge(_label_dictionary.update_stat(compaction_strategy));
    total.merge(_posting_store.update_stat(compaction_strategy));
    return total;
}

void DirectTensorPostingAttribute::reclaim_memory(vespalib::Generation oldest_used_gen) {
    DirectTensorAttribute::reclaim_memory(oldest_used_gen);
    _label_dictionary.reclaim_memory(oldest_used_gen);
    _posting_store.reclaim_memory(oldest_used_gen);
}

void DirectTensorPostingAttribute::before_inc_generation(vespalib::Generation current_gen) {
    _posting_store.freeze();
    DirectTensorAttribute::before_inc_generation(current_gen);
    _label_dictionary.assign_generation(current_gen);
    _posting_store.assign_generation(current_gen);
}

} // namespace search::tensor
