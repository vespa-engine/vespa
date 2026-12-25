// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "btreeaggregator.h"
#include "btreenode.h"
#include "btreenodeallocator.h"
#include "btreerootbase.h"
#include "minmaxaggrcalc.h"
#include "noaggrcalc.h"

namespace vespalib::btree {

template <typename KeyT, typename DataT, typename AggrT, size_t INTERNAL_SLOTS, size_t LEAF_SLOTS,
          class AggrCalcT = NoAggrCalc>
class BTreeBuilder {
public:
    using NodeAllocatorType = BTreeNodeAllocator<KeyT, DataT, AggrT, INTERNAL_SLOTS, LEAF_SLOTS>;
    using BTreeRootBaseType = NodeAllocatorType::BTreeRootBaseType;
    using InternalNodeType = NodeAllocatorType::InternalNodeType;
    using LeafNodeType = NodeAllocatorType::LeafNodeType;
    using Aggregator = BTreeAggregator<KeyT, DataT, AggrT, INTERNAL_SLOTS, LEAF_SLOTS, AggrCalcT>;

private:
    using KeyType = KeyT;
    using DataType = LeafNodeType::DataType;
    using InternalNodeTypeRefPair = InternalNodeType::RefPair;
    using LeafNodeTypeRefPair = LeafNodeType::RefPair;
    using NodeRef = BTreeNode::Ref;

    NodeAllocatorType&                   _allocator;
    int                                  _numInternalNodes;
    int                                  _numLeafNodes;
    uint32_t                             _numInserts;
    std::vector<InternalNodeTypeRefPair> _inodes;
    LeafNodeTypeRefPair                  _leaf;
    AggrCalcT                            _defaultAggrCalc;
    const AggrCalcT&                     _aggrCalc;

    void normalize();
    void allocNewLeafNode();
    [[nodiscard]] InternalNodeType* createInternalNode();

public:
    BTreeBuilder(NodeAllocatorType& allocator);
    BTreeBuilder(NodeAllocatorType& allocator, const AggrCalcT& aggrCalc);
    ~BTreeBuilder();

    void recursiveDelete(NodeRef node);
    void insert(const KeyType& key)
        requires(NoBTreeData<DataT>);
    void insert(const KeyType& key, const DataType& data);
    [[nodiscard]] NodeRef handover();
    void reuse();
    void clear();
};

extern template class BTreeBuilder<uint32_t, uint32_t, NoAggregated, BTreeDefaultTraits::INTERNAL_SLOTS,
                                   BTreeDefaultTraits::LEAF_SLOTS>;
extern template class BTreeBuilder<uint32_t, void, NoAggregated, BTreeDefaultTraits::INTERNAL_SLOTS,
                                   BTreeDefaultTraits::LEAF_SLOTS>;
extern template class BTreeBuilder<uint32_t, int32_t, MinMaxAggregated, BTreeDefaultTraits::INTERNAL_SLOTS,
                                   BTreeDefaultTraits::LEAF_SLOTS, MinMaxAggrCalc>;

} // namespace vespalib::btree
