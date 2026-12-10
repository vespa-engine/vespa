// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "btree_concepts.h"

#include <cstdint>

namespace vespalib::btree {

/**
 * Empty class to use as DataT template parameter for BTree classes to
 * indicate that leaf nodes have no data (similar to std::set having less
 * information than std::map).
 */
class BTreeNoLeafData {
public:
    static BTreeNoLeafData _instance;
};

template <typename KeyT, typename DataT> class BTreeKeyData;

template <typename KeyT, HasBTreeData DataT> class BTreeKeyData<KeyT, DataT> {
public:
    using KeyType = KeyT;
    using DataType = DataT;
    using UnmappedDataType = DataT;

    KeyType  _key;
    DataType _data;

    BTreeKeyData() noexcept : _key(), _data() {}

    BTreeKeyData(const KeyType& key, const DataType& data) noexcept : _key(key), _data(data) {}

    void setData(const DataType& data) { _data = data; }
    [[nodiscard]] const DataType& getData() const { return _data; }

    /**
     * This operator only works when using direct keys.  References to
     * externally stored keys will not be properly sorted.
     */
    [[nodiscard]] bool operator<(const BTreeKeyData& rhs) const noexcept { return _key < rhs._key; }
};

template <typename KeyT, NoBTreeData DataT> class BTreeKeyData<KeyT, DataT> {
public:
    using KeyType = KeyT;
    using DataType = BTreeNoLeafData;
    using UnmappedDataType = DataT;

    KeyType _key;

    BTreeKeyData() noexcept : _key() {}

    explicit BTreeKeyData(const KeyType& key) noexcept : _key(key) {}
    BTreeKeyData(const KeyType& key, const DataType&) noexcept : _key(key) {}

    void setData(const DataType&) {}
    const DataType& getData() const { return BTreeNoLeafData::_instance; }

    /**
     * This operator only works when using direct keys.  References to
     * externally stored keys will not be properly sorted.
     */
    [[nodiscard]] bool operator<(const BTreeKeyData& rhs) const noexcept { return _key < rhs._key; }
};

extern template class BTreeKeyData<uint32_t, uint32_t>;
extern template class BTreeKeyData<uint32_t, int32_t>;

} // namespace vespalib::btree
