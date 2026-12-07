// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "btreenode.h"
#include "btreenodestore.h"

#include <vespa/vespalib/util/array.h>
#include <vespa/vespalib/util/memoryusage.h>

#include <string>
#include <vector>

namespace vespalib::btree {

template <typename, typename, typename, size_t, size_t> class BTreeRootBase;

template <typename KeyT, typename DataT, typename AggrT, size_t INTERNAL_SLOTS, size_t LEAF_SLOTS>
class BTreeNodeAllocator {
public:
    using InternalNodeType = BTreeInternalNode<KeyT, AggrT, INTERNAL_SLOTS>;
    using LeafNodeType = BTreeLeafNode<KeyT, DataT, AggrT, LEAF_SLOTS>;
    using InternalNodeTypeRefPair = InternalNodeType::RefPair;
    using LeafNodeTypeRefPair = LeafNodeType::RefPair;
    using BTreeRootBaseType = BTreeRootBase<KeyT, DataT, AggrT, INTERNAL_SLOTS, LEAF_SLOTS>;
    using NodeStore = BTreeNodeStore<KeyT, DataT, AggrT, INTERNAL_SLOTS, LEAF_SLOTS>;
    using CompactionStrategy = datastore::CompactionStrategy;
    using EntryRef = datastore::EntryRef;
    using DataStoreBase = datastore::DataStoreBase;
    using KeyType = KeyT;

private:
    NodeStore _nodeStore;

    using RefVector = vespalib::Array<BTreeNode::Ref>;
    using BTreeRootBaseTypeVector = vespalib::Array<BTreeRootBaseType*>;

    // Nodes that might not be frozen.
    RefVector               _internalToFreeze;
    RefVector               _leafToFreeze;
    BTreeRootBaseTypeVector _treeToFreeze;

    // Nodes held until freeze is performed
    RefVector _internalHoldUntilFreeze;
    RefVector _leafHoldUntilFreeze;

public:
    BTreeNodeAllocator(const BTreeNodeAllocator& rhs) = delete;
    BTreeNodeAllocator& operator=(const BTreeNodeAllocator& rhs) = delete;
    BTreeNodeAllocator();
    ~BTreeNodeAllocator();

    void disableFreeLists() noexcept { _nodeStore.disableFreeLists(); }

    void disable_entry_hold_list() noexcept { _nodeStore.disable_entry_hold_list(); }

    /**
     * Allocate internal node.
     */
    [[nodiscard]] InternalNodeTypeRefPair allocInternalNode(uint8_t level);

    /*
     * Allocate leaf node.
     */
    [[nodiscard]] LeafNodeTypeRefPair allocLeafNode();
    [[nodiscard]] InternalNodeTypeRefPair thawNode(BTreeNode::Ref nodeRef, InternalNodeType* node);
    [[nodiscard]] LeafNodeTypeRefPair thawNode(BTreeNode::Ref nodeRef, LeafNodeType* node);
    [[nodiscard]] BTreeNode::Ref thawNode(BTreeNode::Ref node);

    /**
     * hold internal node until freeze/generation constraint is satisfied.
     */
    void holdNode(BTreeNode::Ref nodeRef, InternalNodeType* node);

    /**
     * hold leaf node until freeze/generation constraint is satisfied.
     */
    void holdNode(BTreeNode::Ref nodeRef, LeafNodeType* node);

    /**
     * Mark that tree needs to be frozen.  Tree must be kept alive until
     * freeze operation has completed.
     */
    void needFreeze(BTreeRootBaseType* tree);

    /**
     * Freeze all nodes that are not already frozen.
     */
    void freeze();

    /**
     * Try to free held nodes if nobody can be referencing them.
     */
    void reclaim_memory(Generation oldest_used_gen);

    /**
     * Transfer nodes from hold1 lists to hold2 lists, they are no
     * longer referenced by new frozen structures, but readers accessing
     * older versions of the frozen structure must leave before elements
     * can be unheld.
     */
    void assign_generation(Generation current_gen);

    void reclaim_all_memory();

    [[nodiscard]] static bool isValidRef(BTreeNode::Ref ref) noexcept { return NodeStore::isValidRef(ref); }

    [[nodiscard]] bool isLeafRef(BTreeNode::Ref ref) const noexcept {
        if (!isValidRef(ref)) {
            return false;
        }
        return _nodeStore.isLeafRef(ref);
    }

    [[nodiscard]] const InternalNodeType* mapInternalRef(BTreeNode::Ref ref) const noexcept {
        return _nodeStore.mapInternalRef(ref);
    }

    [[nodiscard]] InternalNodeType* mapInternalRef(BTreeNode::Ref ref) noexcept {
        return _nodeStore.mapInternalRef(ref);
    }

    [[nodiscard]] const LeafNodeType* mapLeafRef(BTreeNode::Ref ref) const noexcept {
        return _nodeStore.mapLeafRef(ref);
    }

    [[nodiscard]] LeafNodeType* mapLeafRef(BTreeNode::Ref ref) noexcept { return _nodeStore.mapLeafRef(ref); }

    template <typename NodeType> [[nodiscard]] const NodeType* mapRef(BTreeNode::Ref ref) const noexcept {
        return _nodeStore.template mapRef<NodeType>(ref);
    }

    template <typename NodeType> [[nodiscard]] NodeType* mapRef(BTreeNode::Ref ref) noexcept {
        return _nodeStore.template mapRef<NodeType>(ref);
    }

    [[nodiscard]] InternalNodeTypeRefPair moveInternalNode(const InternalNodeType* node);
    [[nodiscard]] LeafNodeTypeRefPair moveLeafNode(const LeafNodeType* node);
    [[nodiscard]] uint32_t validLeaves(BTreeNode::Ref ref) const noexcept;

    /*
     * Extract level from ref.
     */
    [[nodiscard]] uint32_t getLevel(BTreeNode::Ref ref) const noexcept;
    [[nodiscard]] const KeyType& getLastKey(BTreeNode::Ref node) const noexcept;
    [[nodiscard]] const AggrT& getAggregated(BTreeNode::Ref node) const noexcept;

    [[nodiscard]] vespalib::MemoryUsage getMemoryUsage() const noexcept;

    [[nodiscard]] std::string toString(BTreeNode::Ref ref) const;
    [[nodiscard]] std::string toString(const BTreeNode* node) const;

    [[nodiscard]] bool getCompacting(EntryRef ref) noexcept { return _nodeStore.getCompacting(ref); }

    [[nodiscard]] std::unique_ptr<vespalib::datastore::CompactingBuffers>
    start_compact_worst(const CompactionStrategy& compaction_strategy) {
        return _nodeStore.start_compact_worst(compaction_strategy);
    }

    template <typename FunctionType> void foreach_key(EntryRef ref, FunctionType func) const {
        _nodeStore.foreach_key(ref, func);
    }

    template <typename FunctionType> void foreach(EntryRef ref, FunctionType func) const {
        _nodeStore.foreach(ref, func);
    }

    [[nodiscard]] const NodeStore& getNodeStore() const noexcept { return _nodeStore; }
};

extern template class BTreeNodeAllocator<uint32_t, uint32_t, NoAggregated, BTreeDefaultTraits::INTERNAL_SLOTS,
                                         BTreeDefaultTraits::LEAF_SLOTS>;
extern template class BTreeNodeAllocator<uint32_t, BTreeNoLeafData, NoAggregated, BTreeDefaultTraits::INTERNAL_SLOTS,
                                         BTreeDefaultTraits::LEAF_SLOTS>;
extern template class BTreeNodeAllocator<uint32_t, int32_t, MinMaxAggregated, BTreeDefaultTraits::INTERNAL_SLOTS,
                                         BTreeDefaultTraits::LEAF_SLOTS>;
extern template class BTreeNodeAllocator<datastore::AtomicEntryRef, BTreeNoLeafData, NoAggregated,
                                         BTreeDefaultTraits::INTERNAL_SLOTS, BTreeDefaultTraits::LEAF_SLOTS>;
extern template class BTreeNodeAllocator<datastore::AtomicEntryRef, datastore::AtomicEntryRef, NoAggregated,
                                         BTreeDefaultTraits::INTERNAL_SLOTS, BTreeDefaultTraits::LEAF_SLOTS>;

} // namespace vespalib::btree
