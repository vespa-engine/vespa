// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "btreeroot.h"
#include "noaggrcalc.h"

#include <vespa/check_require.h>

namespace vespalib::datastore {
class CompactionStrategy;
}

namespace vespalib::btree {

/**
 * Class that wraps a btree root and an allocator and that provides the same API as
 * a standalone btree root without needing to pass the allocator to all functions.
 **/
template <typename KeyT, typename DataT, typename AggrT = NoAggregated, typename CompareT = std::less<KeyT>,
          typename TraitsT = BTreeDefaultTraits, class AggrCalcT = NoAggrCalc>
class BTree {
public:
    using TreeType = BTreeRoot<KeyT, DataT, AggrT, CompareT, TraitsT, AggrCalcT>;
    using NodeAllocatorType = BTreeNodeAllocator<KeyT, DataT, AggrT, TraitsT::INTERNAL_SLOTS, TraitsT::LEAF_SLOTS>;
    using Builder = BTreeBuilder<KeyT, DataT, AggrT, TraitsT::INTERNAL_SLOTS, TraitsT::LEAF_SLOTS, AggrCalcT>;
    using InternalNodeType = TreeType::InternalNodeType;
    using LeafNodeType = TreeType::LeafNodeType;
    using KeyType = TreeType::KeyType;
    using DataType = TreeType::DataType;
    using Iterator = TreeType::Iterator;
    using ConstIterator = TreeType::ConstIterator;
    using FrozenView = TreeType::FrozenView;
    using AggrCalcType = TreeType::AggrCalcType;

    BTree(const BTree& rhs) = delete;
    BTree& operator=(BTree& rhs) = delete;
    BTree();
    ~BTree();

    [[nodiscard]] const NodeAllocatorType& getAllocator() const noexcept { return _alloc; }
    [[nodiscard]] NodeAllocatorType& getAllocator() noexcept { return _alloc; }
    void disableFreeLists() noexcept { _alloc.disableFreeLists(); }
    void disable_entry_hold_list() noexcept { _alloc.disable_entry_hold_list(); }
    void clear() { _tree.clear(_alloc); }
    void assign(Builder& rhs) { _tree.assign(rhs, _alloc); }
    [[nodiscard]] bool insert(const KeyType& key, CompareT comp = CompareT())
        requires(NoBTreeData<DataT>)
    {
        return _tree.insert(key, _alloc, comp);
    }
    [[nodiscard]] bool insert(const KeyType& key, const DataType& data, CompareT comp = CompareT()) {
        return _tree.insert(key, data, _alloc, comp);
    }
    void insert(Iterator& itr, const KeyType& key)
        requires(NoBTreeData<DataT>)
    {
        _tree.insert(itr, key);
    }
    void insert(Iterator& itr, const KeyType& key, const DataType& data) { _tree.insert(itr, key, data); }

    [[nodiscard]] Iterator find(const KeyType& key, CompareT comp = CompareT()) const {
        return _tree.find(key, _alloc, comp);
    }
    [[nodiscard]] Iterator lowerBound(const KeyType& key, CompareT comp = CompareT()) const {
        return _tree.lowerBound(key, _alloc, comp);
    }
    [[nodiscard]] Iterator upperBound(const KeyType& key, CompareT comp = CompareT()) const {
        return _tree.upperBound(key, _alloc, comp);
    }
    [[nodiscard]] bool remove(const KeyType& key, CompareT comp = CompareT()) {
        return _tree.remove(key, _alloc, comp);
    }

    void remove(Iterator& itr) { _tree.remove(itr); }
    [[nodiscard]] Iterator begin() const { return _tree.begin(_alloc); }
    [[nodiscard]] FrozenView getFrozenView() const { return _tree.getFrozenView(_alloc); }
    [[nodiscard]] size_t size() const { return _tree.size(_alloc); }
    [[nodiscard]] std::string toString() const { return _tree.toString(_alloc); }
    [[nodiscard]] bool isValid(CompareT comp = CompareT()) const { return _tree.isValid(_alloc, comp); }
    [[nodiscard]] bool isValidFrozen(CompareT comp = CompareT()) const { return _tree.isValidFrozen(_alloc, comp); }
    [[nodiscard]] size_t bitSize() const { return _tree.bitSize(_alloc); }
    [[nodiscard]] size_t bitSize(BTreeNode::Ref node) const { return _tree.bitSize(node, _alloc); }
    void setRoot(BTreeNode::Ref newRoot) { _tree.setRoot(newRoot, _alloc); }
    [[nodiscard]] BTreeNode::Ref getRoot() const { return _tree.getRoot(); }
    [[nodiscard]] vespalib::MemoryUsage getMemoryUsage() const { return _alloc.getMemoryUsage(); }
    [[nodiscard]] const AggrT& getAggregated() const { return _tree.getAggregated(_alloc); }

    void thaw(Iterator& itr) {
        CHECK(&itr.getAllocator() == &getAllocator());
        _tree.thaw(itr);
    }

    void compact_worst(const datastore::CompactionStrategy& compaction_strategy);

    template <typename FunctionType> void foreach_key(FunctionType func) const {
        _alloc.getNodeStore().foreach_key(_tree.getRoot(), func);
    }

    template <typename FunctionType> void foreach(FunctionType func) const {
        _alloc.getNodeStore().foreach(_tree.getRoot(), func);
    }

private:
    NodeAllocatorType _alloc;
    TreeType          _tree;
};

} // namespace vespalib::btree
