// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "direct_posting_store_adapter.hpp"
#include "string_direct_posting_store_adapter.h"

#include <vespa/check_require.h>
#include <vespa/vespalib/btree/minmaxaggrcalc.h>

#include <type_traits>

namespace search::attribute {

template <typename ParentType, typename PostingStoreType, typename EnumStoreType>
StringDirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType>::StringDirectPostingStoreAdapter(
    const PostingStoreType& posting_store, const EnumStoreType& enum_store, bool attr_is_filter)
    : DirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType>(posting_store, enum_store,
                                                                             attr_is_filter) {
}

template <typename ParentType, typename PostingStoreType, typename EnumStoreType>
StringDirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType>::LookupResult
StringDirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType>::lookup(
    const LookupKey& key, vespalib::datastore::EntryRef dictionary_snapshot) const {
    std::string_view keyAsString = key.asString();
    // Assert the unfortunate assumption of the comparators.
    // Should be lifted once they take the length too.
    CHECK(keyAsString.data()[keyAsString.size()] == '\0');
    auto comp = this->_enum_store.string_lookup_comparator(keyAsString.data());
    auto find_result = this->_dict.find_posting_list(comp, dictionary_snapshot);
    if (find_result.first.valid()) {
        auto pidx = find_result.second;
        if (pidx.valid()) {
            // LookupResult only carries int32_t min/max weights
            if constexpr (std::is_same_v<typename PostingStoreType::AggrCalcType, vespalib::btree::MinMaxAggrCalc>) {
                auto minmax = this->_posting_store.getAggregated(pidx);
                return LookupResult(pidx, this->_posting_store.frozenSize(pidx), minmax.getMin(), minmax.getMax(),
                                    find_result.first.ref());
            } else {
                return LookupResult(pidx, this->_posting_store.frozenSize(pidx), 1, 1, find_result.first.ref());
            }
        }
    }
    return LookupResult();
}

template <typename ParentType, typename PostingStoreType, typename EnumStoreType>
void StringDirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType>::collect_folded(
    EnumHandle enum_handle, vespalib::datastore::EntryRef dictionary_snapshot,
    const std::function<void(EnumHandle)>& callback) const {
    this->_dict.collect_folded(vespalib::datastore::EntryRef(enum_handle), dictionary_snapshot,
                               [&callback](vespalib::datastore::EntryRef ref) { callback(ref.ref()); });
}

template <typename ParentType, typename PostingStoreType, typename EnumStoreType>
int64_t StringDirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType>::get_integer_value(
    EnumHandle) const noexcept {
    // This is not supported for string attributes and is never called.
    abort();
}

} // namespace search::attribute
