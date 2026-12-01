// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "direct_posting_store_adapter.hpp"
#include "string_id_direct_posting_store_adapter.h"
#include "string_id_posting_dictionary.h"

#include <vespa/vespalib/btree/minmaxaggrcalc.h>
#include <vespa/vespalib/util/shared_string_repo.h>

#include <cstdlib>
#include <type_traits>

namespace search::attribute {

template <typename ParentType, typename PostingStoreType>
StringIdDirectPostingStoreAdapter<ParentType, PostingStoreType>::StringIdDirectPostingStoreAdapter(
    const PostingStoreType& posting_store, const StringIdPostingDictionary& dict, bool attr_is_filter)
    : DirectPostingStoreAdapterBase<ParentType, PostingStoreType>(posting_store, attr_is_filter), _dict(dict) {
}

template <typename ParentType, typename PostingStoreType>
vespalib::datastore::EntryRef
StringIdDirectPostingStoreAdapter<ParentType, PostingStoreType>::get_dictionary_snapshot() const {
    // The hash dictionary is accessed directly, there is no frozen view.
    return {};
}

template <typename ParentType, typename PostingStoreType>
typename StringIdDirectPostingStoreAdapter<ParentType, PostingStoreType>::LookupResult
StringIdDirectPostingStoreAdapter<ParentType, PostingStoreType>::lookup(const LookupKey& key,
                                                                        vespalib::datastore::EntryRef) const {
    // A string not present in the repo cannot be a key in the dictionary,
    // which owns a reference to each key. Looking it up without adding it
    // avoids interning query terms that have no posting list. The handle
    // keeps the string id alive during the lookup.
    auto handle = vespalib::SharedStringRepo::Handle::find(key.asString());
    if (!handle.has_value()) {
        return LookupResult();
    }
    auto pidx = _dict.find(handle->id());
    if (!pidx.valid()) {
        return LookupResult();
    }
    // The enum handle is the string id, which is also what the attribute
    // vector returns from getEnum().
    EnumHandle enum_handle = handle->id().value();
    // LookupResult only carries int32_t min/max weights
    if constexpr (std::is_same_v<typename PostingStoreType::AggrCalcType, vespalib::btree::MinMaxAggrCalc>) {
        auto minmax = this->_posting_store.getAggregated(pidx);
        return LookupResult(pidx, this->_posting_store.frozenSize(pidx), minmax.getMin(), minmax.getMax(),
                            enum_handle);
    } else {
        return LookupResult(pidx, this->_posting_store.frozenSize(pidx), 1, 1, enum_handle);
    }
}

template <typename ParentType, typename PostingStoreType>
void StringIdDirectPostingStoreAdapter<ParentType, PostingStoreType>::collect_folded(
    EnumHandle enum_handle, vespalib::datastore::EntryRef, const std::function<void(EnumHandle)>& callback) const {
    // Strings are matched exactly, no folding.
    callback(enum_handle);
}

template <typename ParentType, typename PostingStoreType>
int64_t
StringIdDirectPostingStoreAdapter<ParentType, PostingStoreType>::get_integer_value(EnumHandle) const noexcept {
    // Keys are strings, so this is never called.
    abort();
}

} // namespace search::attribute
