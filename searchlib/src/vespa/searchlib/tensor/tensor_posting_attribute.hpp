// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "tensor_posting_attribute.h"

#include <vespa/check_require.h>
#include <vespa/eval/eval/value_type.h>
#include <vespa/searchcommon/attribute/config.h>
#include <vespa/searchlib/common/commit_param.h>
#include <vespa/vespalib/util/exceptions.h>

#include <vespa/searchlib/attribute/string_id_direct_posting_store_adapter.hpp>

#include <algorithm>
#include <cmath>
#include <limits>

namespace search::tensor {

namespace tensor_posting_attribute {

inline const search::attribute::Config& check_config(const search::attribute::Config& cfg) {
    const auto& type = cfg.tensorType();
    if (!type.is_sparse() || type.count_mapped_dimensions() != 1) {
        throw vespalib::IllegalArgumentException(
            "Tensor label postings require a sparse tensor type with exactly one mapped dimension, got tensor type " +
            type.to_spec());
    }
    return cfg;
}

} // namespace tensor_posting_attribute

// NaN is stored as 0; values of too big magnitude are capped to
// the biggest finite float value (of either sign).
template <typename ParentT> float TensorPostingAttribute<ParentT>::to_posting_weight(double value) noexcept {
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

template <typename ParentT>
TensorPostingAttribute<ParentT>::TensorPostingAttribute(std::string_view baseFileName, const Config& cfg)
    : ParentT(baseFileName, tensor_posting_attribute::check_config(cfg)),
      _label_dictionary(),
      _posting_store(_label_dictionary, this->getStatus(), this->getConfig()),
      _posting_store_adapter(_posting_store, _label_dictionary, this->getConfig().getIsFilter()),
      _total_subspaces(0) {
    this->setup_memory_usage_empty();
}

template <typename ParentT> TensorPostingAttribute<ParentT>::~TensorPostingAttribute() {
    _posting_store.disableFreeLists();
    _posting_store.disable_entry_hold_list();
    clear_all_postings();
}

template <typename ParentT> void TensorPostingAttribute<ParentT>::clear_all_postings() {
    _posting_store.clearBuilder();
    this->incGeneration(); // Force freeze
    _label_dictionary.clear_all_posting_lists([this](EntryRef posting_idx) { _posting_store.clear(posting_idx); });
    this->incGeneration(); // Force freeze
}

template <typename ParentT>
void TensorPostingAttribute<ParentT>::collect_sorted_labels(EntryRef ref, std::vector<LabelWeight>& labels) const {
    labels.clear();
    if (!ref.valid()) {
        return;
    }
    collect_labels(ref, labels);
    // labels are unique since there is exactly one mapped dimension and no indexed dimensions
    std::sort(labels.begin(), labels.end(), [](const auto& lhs, const auto& rhs) { return lhs.first < rhs.first; });
}

template <typename ParentT>
void TensorPostingAttribute<ParentT>::add_to_posting_list(vespalib::string_id label, DocId docid, float weight) {
    const LabelPostingStore::KeyDataType addition(docid, weight);
    _label_dictionary.update_posting_list(label, [this, &addition](EntryRef posting_idx) -> EntryRef {
        _posting_store.apply(posting_idx, &addition, &addition + 1, nullptr, nullptr);
        return posting_idx;
    });
}

template <typename ParentT>
void TensorPostingAttribute<ParentT>::remove_from_posting_list(vespalib::string_id label, DocId docid) {
    const uint32_t removal = docid;
    _label_dictionary.update_posting_list(label, [this, &removal](EntryRef posting_idx) -> EntryRef {
        _posting_store.apply(posting_idx, nullptr, nullptr, &removal, &removal + 1);
        return posting_idx;
    });
}

template <typename ParentT>
void TensorPostingAttribute<ParentT>::on_tensor_ref_change(DocId docid, EntryRef old_ref, EntryRef new_ref) {
    std::vector<LabelWeight> old_labels;
    std::vector<LabelWeight> new_labels;
    collect_sorted_labels(old_ref, old_labels);
    collect_sorted_labels(new_ref, new_labels);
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

template <typename ParentT> void TensorPostingAttribute<ParentT>::rebuild_postings() {
    CHECK(_label_dictionary.size() == 0);
    auto&    ref_vector = this->_refVector;
    uint32_t docid_limit = ref_vector.size();
    (void)_posting_store.resizeBitVectors(docid_limit, docid_limit);
    // Count subspaces first, so the memory used for the entries below is exactly
    // what rebuild_transient_memory() reports.
    _total_subspaces = 0;
    for (uint32_t docid = 0; docid < docid_limit; ++docid) {
        _total_subspaces += this->_tensorStore.get_counts(ref_vector[docid].load_relaxed()).subspaces;
    }
    // Collect (label, posting) pairs
    std::vector<RebuildEntry> entries;
    entries.reserve(_total_subspaces);
    std::vector<LabelWeight> labels;
    for (uint32_t docid = 0; docid < docid_limit; ++docid) {
        labels.clear();
        EntryRef ref = ref_vector[docid].load_relaxed();
        if (ref.valid()) {
            collect_labels(ref, labels);
        }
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

template <typename ParentT> bool TensorPostingAttribute<ParentT>::onLoad(vespalib::Executor* executor) {
    if (!ParentT::onLoad(executor)) {
        return false;
    }
    rebuild_postings();
    this->commit(CommitParam::UpdateStats::FORCE);
    // The loader computed the size on disk factor before the postings were rebuilt.
    this->set_memory_usage_at_save_start(this->getStatus().get_used_minus_dead_and_onhold());
    this->set_size_on_disk(this->size_on_disk());
    return true;
}

template <typename ParentT> bool TensorPostingAttribute<ParentT>::addDoc(DocId& docId) {
    bool result = ParentT::addDoc(docId);
    if (_posting_store.resizeBitVectors(this->_refVector.size(), this->_refVector.capacity())) {
        this->incGeneration();
    }
    return result;
}

template <typename ParentT> void TensorPostingAttribute<ParentT>::onShrinkLidSpace() {
    ParentT::onShrinkLidSpace();
    uint32_t committed_doc_id_limit = this->getCommittedDocIdLimit();
    (void)_posting_store.resizeBitVectors(committed_doc_id_limit, committed_doc_id_limit);
}

template <typename ParentT> void TensorPostingAttribute<ParentT>::onCommit() {
    ParentT::onCommit();
    const auto& compaction_strategy = this->getConfig().getCompactionStrategy();
    if (_label_dictionary.consider_compact()) {
        this->incGeneration();
        this->updateStat(CommitParam::UpdateStats::FORCE);
    }
    if (_posting_store.consider_compact_worst_btree_nodes(compaction_strategy)) {
        this->incGeneration();
        this->updateStat(CommitParam::UpdateStats::FORCE);
    }
    if (_posting_store.consider_compact_worst_buffers(compaction_strategy)) {
        this->incGeneration();
        this->updateStat(CommitParam::UpdateStats::FORCE);
    }
}

template <typename ParentT> vespalib::MemoryUsage TensorPostingAttribute<ParentT>::update_stat() {
    auto        total = ParentT::update_stat();
    const auto& compaction_strategy = this->getConfig().getCompactionStrategy();
    total.merge(_label_dictionary.update_stat(compaction_strategy));
    total.merge(_posting_store.update_stat(compaction_strategy));
    return total;
}

template <typename ParentT> void
TensorPostingAttribute<ParentT>::reclaim_memory(vespalib::Generation oldest_used_gen) {
    ParentT::reclaim_memory(oldest_used_gen);
    _label_dictionary.reclaim_memory(oldest_used_gen);
    _posting_store.reclaim_memory(oldest_used_gen);
}

template <typename ParentT>
void TensorPostingAttribute<ParentT>::before_inc_generation(vespalib::Generation current_gen) {
    _posting_store.freeze();
    ParentT::before_inc_generation(current_gen);
    _label_dictionary.assign_generation(current_gen);
    _posting_store.assign_generation(current_gen);
}

} // namespace search::tensor
