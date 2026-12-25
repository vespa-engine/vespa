// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "i_direct_posting_store.h"
#include "i_docid_with_float_weight_posting_store.h"

#include <vespa/searchlib/queryeval/begin_and_end_id.h>
#include <vespa/vespalib/btree/btree_concepts.h>

namespace search {

class BitVector;

/**
 * Class that wraps a set of underlying low-level posting lists and provides an API to search in them.
 */
template <typename IteratorType> class PostingIteratorPack {
public:
    // Posting lists with float weights (see IDocidWithFloatWeightPostingStore) give float weights.
    using weight_type = IteratorType::ValueDataType;

private:
    std::vector<IteratorType> _children;
    uint32_t                  _end_id = endDocId; // docids at or after this are reported as endDocId

public:
    PostingIteratorPack() noexcept : _children() {}
    PostingIteratorPack(PostingIteratorPack&& rhs) noexcept = default;
    PostingIteratorPack& operator=(PostingIteratorPack&& rhs) noexcept = default;

    explicit PostingIteratorPack(std::vector<IteratorType>&& children) noexcept;
    ~PostingIteratorPack();

    // docids at or after the end of the range are reported as endDocId, so users like the
    // WAND algorithm do not look for candidates outside the range.
    uint32_t get_docid(uint32_t ref) const noexcept {
        if (_children[ref].valid()) [[likely]] {
            uint32_t docid = _children[ref].getKey();
            if (docid < _end_id) [[likely]] {
                return docid;
            }
        }
        return endDocId;
    }

    uint32_t seek(uint32_t ref, uint32_t docid) noexcept {
        _children[ref].linearSeek(docid);
        return get_docid(ref);
    }

    weight_type get_weight(uint32_t ref, uint32_t) noexcept
        requires(vespalib::btree::HasBTreeData<weight_type>)
    {
        return _children[ref].getData();
    }

    std::unique_ptr<BitVector> get_hits(uint32_t begin_id, uint32_t end_id);
    void or_hits_into(BitVector& result, uint32_t begin_id);

    uint32_t size() const noexcept { return _children.size(); }
    void initRange(uint32_t begin, uint32_t end) noexcept {
        _end_id = end;
        for (auto& child : _children) {
            child.lower_bound(begin);
        }
    }

private:
    uint32_t next(uint32_t ref) noexcept {
        ++_children[ref];
        return get_docid(ref);
    }
};

using DocidIteratorPack = PostingIteratorPack<DocidIterator>;
using DocidWithWeightIteratorPack = PostingIteratorPack<DocidWithWeightIterator>;
using DocidWithFloatWeightIteratorPack = PostingIteratorPack<DocidWithFloatWeightIterator>;

} // namespace search
