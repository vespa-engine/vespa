// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/vespalib/datastore/entryref.h>

#include <functional>
#include <vector>

namespace vespalib::datastore {
class EntryRefFilter;
}

namespace search {

/**
 * Interface for a dictionary that owns references to posting lists in a
 * posting store (cf. search::attribute::PostingStore).
 *
 * The posting store uses this interface to find and rewrite the
 * references when posting lists are moved, e.g. due to compaction or
 * conversion between bitvectors and btrees.
 */
class IPostingListRefs {
public:
    using EntryRef = vespalib::datastore::EntryRef;
    using EntryRefFilter = vespalib::datastore::EntryRefFilter;

    virtual ~IPostingListRefs() = default;
    /*
     * Scan dictionary and call normalize function for batches of values
     * that pass the filter. Write back modified values to the dictionary.
     * Used by compaction of posting lists when moving short arrays,
     * bitvectors or btree roots.
     */
    virtual bool normalize_posting_lists(std::function<void(std::vector<EntryRef>&)> normalize,
                                         const EntryRefFilter&                       filter) = 0;
    /*
     * Scan dictionary and call callback function for batches of values
     * that pass the filter. Used by compaction of posting lists when
     * moving btree nodes.
     */
    virtual void foreach_posting_list(std::function<void(const std::vector<EntryRef>&)> callback,
                                      const EntryRefFilter&                             filter) = 0;
};

} // namespace search
