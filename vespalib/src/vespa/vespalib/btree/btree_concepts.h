// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <concepts>

namespace vespalib::btree {

class BTreeNoLeafData;

// Concept for btree template argument indicating no btree data.

template <typename DataT>
concept NoBTreeData = std::same_as<DataT, void> || std::same_as<DataT, BTreeNoLeafData>;

template <typename DataT>
concept HasBTreeData = !NoBTreeData<DataT>;

} // namespace vespalib::btree
