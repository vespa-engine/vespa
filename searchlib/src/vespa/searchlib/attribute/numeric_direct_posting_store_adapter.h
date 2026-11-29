// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "direct_posting_store_adapter.h"

#include <vespa/vespalib/datastore/entryref.h>

namespace search::attribute {

/**
 * Adapter used to implement a specific IDirectPostingStore interface for
 * a numeric attribute vector with underlying posting lists (fast-search).
 */
template <typename ParentType, typename PostingStoreType, typename EnumStoreType>
class NumericDirectPostingStoreAdapter
    : public DirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType> {
public:
    using LookupKey = typename ParentType::LookupKey;
    using LookupResult = typename ParentType::LookupResult;

    NumericDirectPostingStoreAdapter(const PostingStoreType& posting_store, const EnumStoreType& enum_store,
                                     bool attr_is_filter);

    LookupResult lookup(const LookupKey& key, vespalib::datastore::EntryRef dictionary_snapshot) const override;
    using EnumHandle = typename ParentType::EnumHandle;
    void collect_folded(EnumHandle enum_handle, vespalib::datastore::EntryRef dictionary_snapshot,
                        const std::function<void(EnumHandle)>& callback) const override;
    int64_t get_integer_value(EnumHandle enum_handle) const noexcept override;
};

} // namespace search::attribute
