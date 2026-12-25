// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "searchiterator.h"

#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/fef/termfieldmatchdata.h>

namespace search::queryeval {

class SearchIteratorPack {
private:
    using MatchDataUP = fef::MatchData::UP;
    std::vector<SearchIterator::UP>       _children;
    std::vector<fef::TermFieldMatchData*> _childMatch;
    MatchDataUP                           _md;
    uint32_t                              _end_id = endDocId; // docids at or after this are reported as endDocId

public:
    SearchIteratorPack();
    ~SearchIteratorPack();
    SearchIteratorPack(SearchIteratorPack&& rhs) noexcept;
    SearchIteratorPack& operator=(SearchIteratorPack&& rhs) noexcept;

    // TODO: use MultiSearch::Children to pass ownership
    SearchIteratorPack(const std::vector<SearchIterator*>&          children,
                       const std::vector<fef::TermFieldMatchData*>& childMatch, MatchDataUP md);

    // TODO: use MultiSearch::Children to pass ownership
    SearchIteratorPack(const std::vector<SearchIterator*>& children, MatchDataUP md);

    // docids at or after the end of the range are reported as endDocId, so users like the
    // WAND algorithm do not look for candidates outside the range.
    uint32_t get_docid(uint32_t ref) const {
        uint32_t docid = _children[ref]->getDocId();
        if (docid < _end_id) [[likely]] {
            return docid;
        }
        return endDocId;
    }

    uint32_t seek(uint32_t ref, uint32_t docid) {
        _children[ref]->seek(docid);
        return get_docid(ref);
    }

    int32_t get_weight(uint32_t ref, uint32_t docid) {
        _children[ref]->doUnpack(docid);
        return _childMatch[ref]->getWeight();
    }

    void unpack(uint32_t ref, uint32_t docid) { _children[ref]->doUnpack(docid); }

    uint32_t size() const { return _children.size(); }
    void initRange(uint32_t begin, uint32_t end) {
        _end_id = end;
        for (auto& child : _children) {
            child->initRange(begin, end);
        }
    }
    std::unique_ptr<BitVector> get_hits(uint32_t begin_id, uint32_t end_id) const;
    void or_hits_into(BitVector& result, uint32_t begin_id) const;
    void transform_children(auto f) {
        for (size_t i = 0; i < _children.size(); ++i) {
            _children[i] = f(std::move(_children[i]), i);
        }
    }
    const fef::MatchData& match_data() const { return *_md; }
};

} // namespace search::queryeval
