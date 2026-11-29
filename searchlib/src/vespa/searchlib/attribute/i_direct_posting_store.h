// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "postinglisttraits.h"

#include <functional>

namespace search::fef {
class TermFieldMatchData;
}
namespace search::queryeval {
class SearchIterator;
}

namespace search {

/**
 * Direct (low-level) iterator over a btree posting list that contains only docids.
 */
using DocidIterator = attribute::PostingListTraits<vespalib::btree::BTreeNoLeafData>::const_iterator;

/**
 * Direct (low-level) iterator over a btree posting list that contains {docid, weight} tuples.
 */
using DocidWithWeightIterator = attribute::PostingListTraits<int32_t>::const_iterator;

/**
 * Baseline interface providing access to dictionary lookups and underlying posting lists for an attribute vector.
 *
 * This is used to speedup query execution for multi-term query operators as InTerm, WeightedSetTerm, DotProduct,
 * Wand.
 */
class IDirectPostingStore {
public:
    struct LookupKey {
        virtual ~LookupKey() = default;
        // It is required that the string is zero terminated
        virtual std::string_view asString() const = 0;
        virtual bool asInteger(int64_t& value) const;
    };

    /*
     * Handle for a dictionary value, comparable to the values returned by
     * IAttributeVector::getEnum() and accepted by getFromEnum() for the
     * attribute vector owning this posting store. All values are valid.
     */
    using EnumHandle = uint32_t;

    /*
     * Result of a dictionary lookup. The term was found if posting_idx is valid.
     */
    struct LookupResult {
        const vespalib::datastore::EntryRef posting_idx;
        const uint32_t                      posting_size;
        const int32_t                       min_weight;
        const int32_t                       max_weight;
        const EnumHandle                    enum_handle;
        LookupResult() : posting_idx(), posting_size(0), min_weight(0), max_weight(0), enum_handle(0) {}
        LookupResult(vespalib::datastore::EntryRef posting_idx_in, uint32_t posting_size_in, int32_t min_weight_in,
                     int32_t max_weight_in, EnumHandle enum_handle_in)
            : posting_idx(posting_idx_in),
              posting_size(posting_size_in),
              min_weight(min_weight_in),
              max_weight(max_weight_in),
              enum_handle(enum_handle_in) {}
    };
    virtual vespalib::datastore::EntryRef get_dictionary_snapshot() const = 0;
    virtual LookupResult lookup(const LookupKey& key, vespalib::datastore::EntryRef dictionary_snapshot) const = 0;

    // Convenience only use by various tests.
    LookupResult lookup(std::string_view term, vespalib::datastore::EntryRef dictionary_snapshot) const;
    /*
     * Collect enum handles (via callback) where folded
     * (e.g. lowercased) value equals the folded value for enum_handle.
     */
    virtual void collect_folded(EnumHandle enum_handle, vespalib::datastore::EntryRef dictionary_snapshot,
                                const std::function<void(EnumHandle)>& callback) const = 0;
    virtual bool has_btree_iterator(vespalib::datastore::EntryRef posting_idx) const noexcept = 0;
    virtual std::unique_ptr<queryeval::SearchIterator>
    make_bitvector_iterator(vespalib::datastore::EntryRef posting_idx, uint32_t doc_id_limit,
                            fef::TermFieldMatchData& match_data, bool strict) const = 0;
    virtual bool has_bitvector(vespalib::datastore::EntryRef posting_idx) const noexcept = 0;
    virtual int64_t get_integer_value(EnumHandle enum_handle) const noexcept = 0;

    /**
     * Returns true when btree posting list iterators are present for all terms.
     *
     * This means btree posting lists exist in addition to eventual bitvector posting lists.
     */
    virtual bool has_always_btree_iterator() const noexcept = 0;
    virtual ~IDirectPostingStore() = default;
};

} // namespace search
