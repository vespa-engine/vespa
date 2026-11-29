// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/searchlib/attribute/i_docid_with_float_weight_posting_store.h>
#include <vespa/searchlib/attribute/postingstore.h>
#include <vespa/searchlib/attribute/string_id_direct_posting_store_adapter.h>
#include <vespa/searchlib/attribute/string_id_posting_dictionary.h>
#include <vespa/vespalib/datastore/entryref.h>
#include <vespa/vespalib/util/string_id.h>

#include <string_view>
#include <vector>

namespace search::attribute {
class Config;
}
namespace vespalib {
class Executor;
}

namespace search::tensor {

/**
 * Interface for a tensor attribute that keeps a dictionary of all tensor
 * labels with a posting list per label (cf. TensorPostingAttribute).
 */
class ITensorPostingAttribute {
public:
    using LabelDictionary = attribute::StringIdPostingDictionary;
    using LabelPostingStore = attribute::PostingStore<float>;
    // Temporary (label, posting) entry used when rebuilding postings on load.
    using RebuildEntry = std::pair<vespalib::string_id, LabelPostingStore::KeyDataType>;

    virtual const LabelDictionary& get_label_dictionary() const noexcept = 0;
    virtual const LabelPostingStore& get_posting_store() const noexcept = 0;
    /*
     * Total number of subspaces (labels) over all stored tensors.
     * Only to be used by the writer thread.
     */
    virtual uint64_t get_total_subspaces() const noexcept = 0;
    /*
     * Transient memory used when rebuilding postings on load, given the
     * total number of subspaces over all stored tensors.
     */
    static constexpr size_t rebuild_transient_memory(uint64_t total_subspaces) noexcept {
        return total_subspaces * sizeof(RebuildEntry);
    }

protected:
    ~ITensorPostingAttribute() = default;
};

/**
 * Tensor attribute storing full tensors (like ParentT), that also
 * keeps a dictionary of all tensor labels with a posting list per label.
 * The dictionary is keyed by the string ids of the labels (cf. vespalib::SharedStringRepo),
 * which are already present in the stored tensors.
 * The posting lists contain {docid, weight} where weight is the tensor cell value
 * (assumed to be "float" and converted otherwise; capped to finite values, and
 * NaN is stored as 0).
 *
 * Only sparse tensor types with exactly one mapped dimension are supported.
 * Labels are matched exactly (cased).
 *
 * ParentT is the tensor attribute class used to store the tensors; the
 * subclass extracts the labels of a stored tensor (see collect_labels).
 */
template <typename ParentT>
class TensorPostingAttribute : public ParentT, public ITensorPostingAttribute {
public:
    using Config = search::attribute::Config;
    using DocId = typename ParentT::DocId;
    using EntryRef = vespalib::datastore::EntryRef;
    using PostingStoreAdapter =
        attribute::StringIdDirectPostingStoreAdapter<IDocidWithFloatWeightPostingStore, LabelPostingStore>;
    using LabelWeight = std::pair<vespalib::string_id, float>;

private:
    LabelDictionary     _label_dictionary;
    LabelPostingStore   _posting_store;
    PostingStoreAdapter _posting_store_adapter;
    uint64_t            _total_subspaces;

    void collect_sorted_labels(EntryRef ref, std::vector<LabelWeight>& labels) const;
    void add_to_posting_list(vespalib::string_id label, DocId docid, float weight);
    void remove_from_posting_list(vespalib::string_id label, DocId docid);
    void clear_all_postings();
    void rebuild_postings();

protected:
    /*
     * Append the (label, weight) pairs of the tensor stored at ref to labels,
     * in any order. An invalid ref gives no labels.
     */
    virtual void collect_labels(EntryRef ref, std::vector<LabelWeight>& labels) const = 0;

    void on_tensor_ref_change(DocId docid, EntryRef old_ref, EntryRef new_ref) override;
    vespalib::MemoryUsage update_stat() override;
    bool onLoad(vespalib::Executor* executor) override;

public:
    // Convert a cell value to a posting weight.
    static float to_posting_weight(double value) noexcept;

    TensorPostingAttribute(std::string_view baseFileName, const Config& cfg);
    ~TensorPostingAttribute() override;

    bool addDoc(DocId& docId) override;
    void onCommit() override;
    void onShrinkLidSpace() override;
    void reclaim_memory(vespalib::Generation oldest_used_gen) override;
    void before_inc_generation(vespalib::Generation current_gen) override;
    const IDocidWithFloatWeightPostingStore* label_posting_store() const override { return &_posting_store_adapter; }

    const LabelDictionary& get_label_dictionary() const noexcept override { return _label_dictionary; }
    const LabelPostingStore& get_posting_store() const noexcept override { return _posting_store; }
    uint64_t get_total_subspaces() const noexcept override { return _total_subspaces; }
};

} // namespace search::tensor
