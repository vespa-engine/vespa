// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "direct_posting_store_adapter.h"
#include "i_enum_store_dictionary.h"

#include <vespa/check_require.h>
#include <vespa/searchlib/queryeval/searchiterator.h>

namespace search::attribute {

template <typename ParentType, typename PostingStoreType>
DirectPostingStoreAdapterBase<ParentType, PostingStoreType>::DirectPostingStoreAdapterBase(
    const PostingStoreType& posting_store, bool attr_is_filter)
    : _posting_store(posting_store), _attr_is_filter(attr_is_filter) {
}

template <typename ParentType, typename PostingStoreType>
std::unique_ptr<queryeval::SearchIterator>
DirectPostingStoreAdapterBase<ParentType, PostingStoreType>::make_bitvector_iterator(
    vespalib::datastore::EntryRef posting_idx, uint32_t doc_id_limit, fef::TermFieldMatchData& match_data,
    bool strict) const {
    return _posting_store.make_bitvector_iterator(posting_idx, doc_id_limit, match_data, strict);
}

template <typename ParentType, typename PostingStoreType>
bool DirectPostingStoreAdapterBase<ParentType, PostingStoreType>::has_btree_iterator(
    vespalib::datastore::EntryRef posting_idx) const noexcept {
    return _posting_store.has_btree(posting_idx);
}

template <typename ParentType, typename PostingStoreType>
bool DirectPostingStoreAdapterBase<ParentType, PostingStoreType>::has_bitvector(
    vespalib::datastore::EntryRef posting_idx) const noexcept {
    return _posting_store.has_bitvector(posting_idx);
}

template <typename ParentType, typename PostingStoreType>
void DirectPostingStoreAdapterBase<ParentType, PostingStoreType>::create(vespalib::datastore::EntryRef posting_idx,
                                                                         std::vector<IteratorType>&    dst) const {
    CHECK(posting_idx.valid());
    _posting_store.beginFrozen(posting_idx, dst);
}

template <typename ParentType, typename PostingStoreType>
DirectPostingStoreAdapterBase<ParentType, PostingStoreType>::IteratorType
DirectPostingStoreAdapterBase<ParentType, PostingStoreType>::create(vespalib::datastore::EntryRef posting_idx) const {
    CHECK(posting_idx.valid());
    return _posting_store.beginFrozen(posting_idx);
}

template <typename ParentType, typename PostingStoreType, typename EnumStoreType>
DirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType>::DirectPostingStoreAdapter(
    const PostingStoreType& posting_store, const EnumStoreType& enum_store, bool attr_is_filter)
    : DirectPostingStoreAdapterBase<ParentType, PostingStoreType>(posting_store, attr_is_filter),
      _enum_store(enum_store),
      _dict(enum_store.get_dictionary()) {
}

template <typename ParentType, typename PostingStoreType, typename EnumStoreType>
vespalib::datastore::EntryRef
DirectPostingStoreAdapter<ParentType, PostingStoreType, EnumStoreType>::get_dictionary_snapshot() const {
    return _dict.get_frozen_root();
}

} // namespace search::attribute
