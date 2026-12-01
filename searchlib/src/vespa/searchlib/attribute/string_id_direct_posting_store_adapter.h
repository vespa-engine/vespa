// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "direct_posting_store_adapter.h"

#include <vespa/vespalib/datastore/entryref.h>

namespace search::attribute {

class StringIdPostingDictionary;

/**
 * Adapter used to implement a specific IDirectPostingStore interface for
 * posting lists found via a StringIdPostingDictionary, where the lookup
 * key is a string that is mapped to a string id (cf. vespalib::SharedStringRepo).
 *
 * The enum_handle of a lookup result is the value of the string id, as
 * there is no enum store.
 */
template <typename ParentType, typename PostingStoreType>
class StringIdDirectPostingStoreAdapter : public DirectPostingStoreAdapterBase<ParentType, PostingStoreType> {
    const StringIdPostingDictionary& _dict;

public:
    using LookupKey = typename ParentType::LookupKey;
    using LookupResult = typename ParentType::LookupResult;

    StringIdDirectPostingStoreAdapter(const PostingStoreType& posting_store, const StringIdPostingDictionary& dict,
                                      bool attr_is_filter);

    vespalib::datastore::EntryRef get_dictionary_snapshot() const override;
    LookupResult lookup(const LookupKey& key, vespalib::datastore::EntryRef dictionary_snapshot) const override;
    using EnumHandle = typename ParentType::EnumHandle;
    void collect_folded(EnumHandle enum_handle, vespalib::datastore::EntryRef dictionary_snapshot,
                        const std::function<void(EnumHandle)>& callback) const override;
    int64_t get_integer_value(EnumHandle enum_handle) const noexcept override;
};

} // namespace search::attribute
