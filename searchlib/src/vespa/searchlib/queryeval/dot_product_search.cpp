// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "dot_product_search.h"

#include "iterator_pack.h"

#include <vespa/check_require.h>
#include <vespa/vespalib/objects/visit.h>

using search::fef::MatchData;
using search::fef::TermFieldMatchData;
using vespalib::ObjectVisitor;

namespace search::queryeval {

template <typename HEAP, typename IteratorPack, typename WeightType = int32_t>
class DotProductSearchImpl : public DotProductSearch {
private:
    using ref_t = uint32_t;
    using Weights = std::span<const WeightType>;

    struct CmpDocId {
        const uint32_t* termPos;
        CmpDocId(const uint32_t* tp) noexcept : termPos(tp) {}
        bool operator()(const ref_t& a, const ref_t& b) const noexcept { return (termPos[a] < termPos[b]); }
    };

    TermFieldMatchData&     _tmd;
    std::vector<WeightType> _weights_data;
    Weights                 _weights;
    std::vector<uint32_t>   _termPos;
    CmpDocId                _cmpDocId;
    std::vector<ref_t>      _data_space;
    ref_t*                  _data_begin;
    ref_t*                  _data_stash;
    ref_t*                  _data_end;
    IteratorPack            _children;
    bool                    _act_as_filter;

    void seek_child(ref_t child, uint32_t docId) { _termPos[child] = _children.seek(child, docId); }

public:
    DotProductSearchImpl(TermFieldMatchData& tmd, bool act_as_filter, Weights weights, IteratorPack&& iteratorPack,
                         std::vector<WeightType> owned_weights = {})
        : _tmd(tmd),
          _weights_data(std::move(owned_weights)),
          _weights(_weights_data.empty() ? weights : Weights(_weights_data)),
          _termPos(_weights.size()),
          _cmpDocId(&_termPos[0]),
          _data_space(),
          _data_begin(nullptr),
          _data_stash(nullptr),
          _data_end(nullptr),
          _children(std::move(iteratorPack)),
          _act_as_filter(act_as_filter) {
        HEAP::require_left_heap();
        CHECK(_weights.size() > 0);
        CHECK(_weights.size() == _children.size());
        _data_space.reserve(_weights.size());
        for (size_t i = 0; i < _weights.size(); ++i) {
            _data_space.push_back(i);
        }
        _data_begin = &_data_space[0];
        _data_end = _data_begin + _data_space.size();
        if (_act_as_filter || _tmd.isNotNeeded()) {
            _tmd.setRawScore(TermFieldMatchData::invalidId(), 0.0);
        }
    }
    ~DotProductSearchImpl() override;

    void doSeek(uint32_t docId) override {
        while (_data_stash < _data_end) {
            seek_child(*_data_stash, docId);
            HEAP::push(_data_begin, ++_data_stash, _cmpDocId);
        }
        while (_termPos[HEAP::front(_data_begin, _data_stash)] < docId) {
            seek_child(HEAP::front(_data_begin, _data_stash), docId);
            HEAP::adjust(_data_begin, _data_stash, _cmpDocId);
        }
        setDocId(_termPos[HEAP::front(_data_begin, _data_stash)]);
    }

    void doUnpack(uint32_t docId) override {
        if (!_act_as_filter && !_tmd.isNotNeeded()) {
            feature_t score = 0.0;
            while ((_data_begin < _data_stash) && _termPos[HEAP::front(_data_begin, _data_stash)] == docId) {
                HEAP::pop(_data_begin, _data_stash--, _cmpDocId);
                const ref_t child = *_data_stash;
                double      tmp = _weights[child];
                tmp *= _children.get_weight(child, docId);
                score += tmp;
            };
            _tmd.setRawScore(docId, score);
        } else {
            _tmd.resetOnlyDocId(docId);
        }
    }

    void initRange(uint32_t begin, uint32_t end) override {
        DotProductSearch::initRange(begin, end);
        _children.initRange(begin, end);
        for (size_t i = 0; i < _children.size(); ++i) {
            _termPos[i] = _children.get_docid(i);
        }
        _data_stash = _data_begin;
        while (_data_stash < _data_end) {
            HEAP::push(_data_begin, ++_data_stash, _cmpDocId);
        }
    }
    Trinary is_strict() const final { return Trinary::True; }

    void visitMembers(vespalib::ObjectVisitor&) const override {}
};

template <typename HEAP, typename IteratorPack, typename WeightType>
DotProductSearchImpl<HEAP, IteratorPack, WeightType>::~DotProductSearchImpl() = default;

class SingleTermDotProductSearch : public DotProductSearch {
public:
    SingleTermDotProductSearch(TermFieldMatchData& tmd, SearchIterator::UP child, const TermFieldMatchData& childTmd,
                               feature_t weight, MatchData::UP md)
        : _child(std::move(child)), _childTmd(childTmd), _tmd(tmd), _weight(weight), _md(std::move(md)) {}
    ~SingleTermDotProductSearch() override;

private:
    void doSeek(uint32_t docid) override {
        _child->doSeek(docid);
        setDocId(_child->getDocId());
    }

    void doUnpack(uint32_t docid) override {
        _child->doUnpack(docid);
        _tmd.setRawScore(docid, _weight * _childTmd.getWeight());
    }

    void initRange(uint32_t beginId, uint32_t endId) override {
        SearchIterator::initRange(beginId, endId);
        _child->initRange(beginId, endId);
        setDocId(_child->getDocId());
    }
    SearchIterator::UP        _child;
    const TermFieldMatchData& _childTmd;
    TermFieldMatchData&       _tmd;
    feature_t                 _weight;
    MatchData::UP             _md;
};

SingleTermDotProductSearch::~SingleTermDotProductSearch() = default;

//-----------------------------------------------------------------------------

SearchIterator::UP DotProductSearch::create(const std::vector<SearchIterator*>& children, TermFieldMatchData& tmd,
                                            bool act_as_filter, const std::vector<TermFieldMatchData*>& childMatch,
                                            const std::vector<int32_t>& weights, MatchData::UP md) {
    using ArrayHeapImpl = DotProductSearchImpl<vespalib::LeftArrayHeap, SearchIteratorPack>;
    using HeapImpl = DotProductSearchImpl<vespalib::LeftHeap, SearchIteratorPack>;

    if (childMatch.size() == 1) {
        return std::make_unique<SingleTermDotProductSearch>(tmd, SearchIterator::UP(children[0]), *childMatch[0],
                                                            weights[0], std::move(md));
    }
    if (childMatch.size() < 128) {
        return std::make_unique<ArrayHeapImpl>(tmd, act_as_filter, weights,
                                               SearchIteratorPack(children, childMatch, std::move(md)));
    }
    return std::make_unique<HeapImpl>(tmd, act_as_filter, weights,
                                      SearchIteratorPack(children, childMatch, std::move(md)));
}

//-----------------------------------------------------------------------------

SearchIterator::UP DotProductSearch::create(
    TermFieldMatchData& tmd, bool act_as_filter,
    std::variant<std::reference_wrapper<const std::vector<int32_t>>, std::vector<int32_t>> weights,
    std::vector<DocidWithWeightIterator>&&                                                 iterators) {
    using ArrayHeapImpl = DotProductSearchImpl<vespalib::LeftArrayHeap, DocidWithWeightIteratorPack>;
    using HeapImpl = DotProductSearchImpl<vespalib::LeftHeap, DocidWithWeightIteratorPack>;

    std::vector<int32_t>     owned_weights;
    std::span<const int32_t> weights_ref;
    if (weights.index() == 1) {
        owned_weights = std::move(std::get<1>(weights));
    } else {
        weights_ref = std::get<0>(weights).get();
    }
    if (iterators.size() < 128) {
        return std::make_unique<ArrayHeapImpl>(tmd, act_as_filter, weights_ref,
                                               DocidWithWeightIteratorPack(std::move(iterators)),
                                               std::move(owned_weights));
    }
    return std::make_unique<HeapImpl>(tmd, act_as_filter, weights_ref,
                                      DocidWithWeightIteratorPack(std::move(iterators)), std::move(owned_weights));
}

//-----------------------------------------------------------------------------

SearchIterator::UP DotProductSearch::create(TermFieldMatchData& tmd, bool act_as_filter,
                                            const std::vector<double>&                  weights,
                                            std::vector<DocidWithFloatWeightIterator>&& iterators) {
    using ArrayHeapImpl = DotProductSearchImpl<vespalib::LeftArrayHeap, DocidWithFloatWeightIteratorPack, double>;
    using HeapImpl = DotProductSearchImpl<vespalib::LeftHeap, DocidWithFloatWeightIteratorPack, double>;

    if (iterators.size() < 128) {
        return std::make_unique<ArrayHeapImpl>(tmd, act_as_filter, weights,
                                               DocidWithFloatWeightIteratorPack(std::move(iterators)));
    }
    return std::make_unique<HeapImpl>(tmd, act_as_filter, weights,
                                      DocidWithFloatWeightIteratorPack(std::move(iterators)));
}

//-----------------------------------------------------------------------------

} // namespace search::queryeval
