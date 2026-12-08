// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "btree_concepts.h"
#include "btreeiterator.h"
#include "btreenode.h"
#include "btreenodeallocator.h"
#include "btreerootbase.h"
#include "minmaxaggrcalc.h"
#include "noaggrcalc.h"

namespace vespalib::btree {

template <typename, typename, typename, size_t, size_t> class BTreeNodeAllocator;
template <typename, typename, typename, size_t, size_t, class> class BTreeBuilder;
template <typename, typename, typename, size_t, size_t, class> class BTreeAggregator;

template <typename KeyT, typename DataT, typename AggrT = NoAggregated, typename CompareT = std::less<KeyT>,
          typename TraitsT = BTreeDefaultTraits>
class BTreeRootT : public BTreeRootBase<KeyT, DataT, AggrT, TraitsT::INTERNAL_SLOTS, TraitsT::LEAF_SLOTS> {
public:
    using ParentType = BTreeRootBase<KeyT, DataT, AggrT, TraitsT::INTERNAL_SLOTS, TraitsT::LEAF_SLOTS>;
    using NodeAllocatorType = ParentType::NodeAllocatorType;
    using KeyDataType = BTreeKeyData<KeyT, DataT>;
    using InternalNodeType = ParentType::InternalNodeType;
    using LeafNodeType = ParentType::LeafNodeType;
    using LeafNodeTempType = BTreeLeafNodeTemp<KeyT, DataT, AggrT, TraitsT::LEAF_SLOTS>;
    using Iterator = BTreeIterator<KeyT, DataT, AggrT, CompareT, TraitsT>;
    using ConstIterator = BTreeConstIterator<KeyT, DataT, AggrT, CompareT, TraitsT>;
    using KeyType = ParentType::KeyType;
    using DataType = ParentType::DataType;

protected:
    using BTreeRootBaseType = ParentType::BTreeRootBaseType;
    using BTreeRootTType = BTreeRootT<KeyT, DataT, AggrT, CompareT, TraitsT>;
    using InternalNodeTypeRefPair = InternalNodeType::RefPair;
    using LeafNodeTypeRefPair = LeafNodeType::RefPair;
    using ParentType::_root;
    using ParentType::getFrozenRoot;
    using ParentType::getFrozenRootRelaxed;
    using ParentType::isFrozen;

    std::string toString(BTreeNode::Ref node, const NodeAllocatorType& allocator) const;

public:
    /**
     * Read view of the frozen version of the tree.
     * Should be used by reader threads.
     **/
    class FrozenView {
    private:
        BTreeNode::Ref                 _frozenRoot;
        const NodeAllocatorType* const _allocator;

    public:
        using Iterator = ConstIterator;
        FrozenView() : _frozenRoot(BTreeNode::Ref()), _allocator(nullptr) {}
        FrozenView(BTreeNode::Ref frozenRoot, const NodeAllocatorType& allocator)
            : _frozenRoot(frozenRoot), _allocator(&allocator) {}
        [[nodiscard]] ConstIterator find(const KeyType& key, CompareT comp = CompareT()) const;
        [[nodiscard]] ConstIterator lowerBound(const KeyType& key, CompareT comp = CompareT()) const;
        [[nodiscard]] ConstIterator upperBound(const KeyType& key, CompareT comp = CompareT()) const;
        [[nodiscard]] ConstIterator begin() const { return ConstIterator(_frozenRoot, *_allocator); }
        void begin(std::vector<ConstIterator>& where) const { where.emplace_back(_frozenRoot, *_allocator); }

        [[nodiscard]] BTreeNode::Ref getRoot() const { return _frozenRoot; }
        [[nodiscard]] size_t size() const {
            if (NodeAllocatorType::isValidRef(_frozenRoot)) {
                return _allocator->validLeaves(_frozenRoot);
            }
            return 0u;
        }
        [[nodiscard]] const NodeAllocatorType& getAllocator() const { return *_allocator; }

        [[nodiscard]] const AggrT& getAggregated() const { return _allocator->getAggregated(_frozenRoot); }

        [[nodiscard]] bool empty() const { return !_frozenRoot.valid(); }

        template <typename FunctionType> void foreach_key(FunctionType func) const {
            _allocator->getNodeStore().foreach_key(_frozenRoot, func);
        }

        template <typename FunctionType> void foreach(FunctionType func) const {
            _allocator->getNodeStore().foreach(_frozenRoot, func);
        }
    };

private:
    static Iterator findHelper(BTreeNode::Ref root, const KeyType& key, const NodeAllocatorType& allocator,
                               CompareT comp = CompareT());

    static Iterator lowerBoundHelper(BTreeNode::Ref root, const KeyType& key, const NodeAllocatorType& allocator,
                                     CompareT comp = CompareT());

    static Iterator upperBoundHelper(BTreeNode::Ref root, const KeyType& key, const NodeAllocatorType& allocator,
                                     CompareT comp = CompareT());

public:
    BTreeRootT();
    ~BTreeRootT();

    void clear(NodeAllocatorType& allocator);

    [[nodiscard]] Iterator find(const KeyType& key, const NodeAllocatorType& allocator,
                                CompareT comp = CompareT()) const;

    [[nodiscard]] Iterator lowerBound(const KeyType& key, const NodeAllocatorType& allocator,
                                      CompareT comp = CompareT()) const;
    [[nodiscard]] Iterator upperBound(const KeyType& key, const NodeAllocatorType& allocator,
                                      CompareT comp = CompareT()) const;

    [[nodiscard]] Iterator begin(const NodeAllocatorType& allocator) const { return Iterator(_root, allocator); }

    [[nodiscard]] FrozenView getFrozenView(const NodeAllocatorType& allocator) const {
        return FrozenView(getFrozenRoot(), allocator);
    }

    [[nodiscard]] size_t size(const NodeAllocatorType& allocator) const;
    [[nodiscard]] size_t frozenSize(const NodeAllocatorType& allocator) const;
    [[nodiscard]] std::string toString(const NodeAllocatorType& allocator) const;
    [[nodiscard]] size_t bitSize(const NodeAllocatorType& allocator) const;
    [[nodiscard]] size_t bitSize(BTreeNode::Ref node, const NodeAllocatorType& allocator) const;
    void thaw(Iterator& itr);
};

template <typename KeyT, typename DataT, typename AggrT = NoAggregated, typename CompareT = std::less<KeyT>,
          typename TraitsT = BTreeDefaultTraits, class AggrCalcT = NoAggrCalc>
class BTreeRoot : public BTreeRootT<KeyT, DataT, AggrT, CompareT, TraitsT> {
public:
    using ParentType = BTreeRootT<KeyT, DataT, AggrT, CompareT, TraitsT>;
    using Parent2Type = ParentType::ParentType;
    using NodeAllocatorType = ParentType::NodeAllocatorType;
    using KeyType = ParentType::KeyType;
    using DataType = ParentType::DataType;
    using LeafNodeType = ParentType::LeafNodeType;
    using InternalNodeType = ParentType::InternalNodeType;
    using LeafNodeTypeRefPair = ParentType::LeafNodeTypeRefPair;
    using InternalNodeTypeRefPair = ParentType::InternalNodeTypeRefPair;
    using Iterator = ParentType::Iterator;
    using Builder = BTreeBuilder<KeyT, DataT, AggrT, TraitsT::INTERNAL_SLOTS, TraitsT::LEAF_SLOTS, AggrCalcT>;
    using Aggregator = BTreeAggregator<KeyT, DataT, AggrT, TraitsT::INTERNAL_SLOTS, TraitsT::LEAF_SLOTS, AggrCalcT>;
    using AggrCalcType = AggrCalcT;
    using Parent2Type::_root;
    using Parent2Type::getFrozenRoot;
    using Parent2Type::getFrozenRootRelaxed;
    using Parent2Type::isFrozen;

protected:
    [[nodiscard]] bool isValid(BTreeNode::Ref node, bool ignoreMinSlots, uint32_t level,
                               const NodeAllocatorType& allocator, CompareT comp, AggrCalcT aggrCalc) const;

public:
    /**
     * Create a tree from a tree builder.  This is a destructive
     * assignment, old content of tree is destroyed and tree
     * builder is emptied when tree grabs ownership of nodes.
     */
    void assign(Builder& rhs, NodeAllocatorType& allocator);

    [[nodiscard]] bool insert(const KeyType& key, NodeAllocatorType& allocator, CompareT comp = CompareT(),
                              const AggrCalcT& aggrCalc = AggrCalcT())
        requires(NoBTreeData<DataT>);
    [[nodiscard]] bool insert(const KeyType& key, const DataType& data, NodeAllocatorType& allocator,
                              CompareT comp = CompareT(), const AggrCalcT& aggrCalc = AggrCalcT());

    void insert(Iterator& itr, const KeyType& key, const AggrCalcT& aggrCalc = AggrCalcT())
        requires(NoBTreeData<DataT>);
    void insert(Iterator& itr, const KeyType& key, const DataType& data, const AggrCalcT& aggrCalc = AggrCalcT());

    [[nodiscard]] bool remove(const KeyType& key, NodeAllocatorType& allocator, CompareT comp = CompareT(),
                              const AggrCalcT& aggrCalc = AggrCalcT());

    void remove(Iterator& itr, const AggrCalcT& aggrCalc = AggrCalcT());

    [[nodiscard]] bool isValid(const NodeAllocatorType& allocator, CompareT comp = CompareT()) const;

    [[nodiscard]] bool isValidFrozen(const NodeAllocatorType& allocator, CompareT comp = CompareT()) const;

    void move_nodes(NodeAllocatorType& allocator);
};

extern template class BTreeRootT<uint32_t, uint32_t, NoAggregated>;
extern template class BTreeRootT<uint32_t, BTreeNoLeafData, NoAggregated>;
extern template class BTreeRootT<uint32_t, int32_t, MinMaxAggregated>;
extern template class BTreeRoot<uint32_t, uint32_t, NoAggregated>;
extern template class BTreeRoot<uint32_t, BTreeNoLeafData, NoAggregated>;
extern template class BTreeRoot<uint32_t, int32_t, MinMaxAggregated, std::less<uint32_t>, BTreeDefaultTraits,
                                MinMaxAggrCalc>;

} // namespace vespalib::btree
