// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "nearsearch.h"

#include "i_element_gap_inspector.h"
#include "near_search_flags.h"
#include "near_search_utils.h"

#include <vespa/check_require.h>
#include <vespa/vespalib/objects/visit.h>
#include <vespa/vespalib/util/priority_queue.h>

#include <map>

#include <vespa/log/logf.h>
LOG_SETUP(".nearsearch");

using search::queryeval::IElementGapInspector;
using search::queryeval::near_search_utils::BoolMatchResult;
using search::queryeval::near_search_utils::ElementIdMatchResult;
using search::queryeval::near_search_utils::SpanMatchResult;

namespace search::queryeval {

namespace {

using search::fef::ElementGap;
using search::fef::TermFieldMatchData;
using search::fef::TermFieldMatchDataArray;
using search::fef::TermFieldMatchDataPosition;
using search::fef::TermFieldMatchDataPositionKey;

template <typename T>
void setup_fields(uint32_t window, const IElementGapInspector& element_gap_inspector, std::vector<T>& matchers,
                  const TermFieldMatchDataArray& in, uint32_t terms, uint32_t num_negative_terms,
                  uint32_t exclusion_distance) {
    std::map<uint32_t, uint32_t> fields;
    for (size_t i = 0; i < in.size(); ++i) {
        ++fields[in[i]->getFieldId()];
    }
    for (auto [field, cnt] : fields) {
        if (cnt == terms) {
            matchers.emplace_back(window, element_gap_inspector.get_element_gap(field), field, in, num_negative_terms,
                                  exclusion_distance, field);
        }
    }
}

TermFieldMatchDataPositionKey calc_window_end_pos(const TermFieldMatchDataPosition& pos, uint32_t window,
                                                  ElementGap element_gap) {
    if (!element_gap.has_value() || pos.getElementLen() + element_gap.value() > pos.getPosition() + window) {
        return {pos.getElementId(), pos.getPosition() + window};
    } else {
        return {pos.getElementId() + 1, pos.getPosition() + window - pos.getElementLen() - element_gap.value()};
    }
}

} // namespace

void NearSearchBase::MatcherBase::hide_positive_terms_from_ranking() {
    uint32_t size = _inputs.size();
    uint32_t num_positive_terms = size - _num_negative_terms;
    for (uint32_t i = 0; i < num_positive_terms; ++i) {
        _inputs[i]->set_hidden_from_ranking();
    }
}

void NearSearchBase::MatcherBase::filter_positive_terms(uint32_t docid, std::span<const MatchSpan> match_spans) {
    uint32_t size = _inputs.size();
    uint32_t num_positive_terms = size - _num_negative_terms;
    for (uint32_t i = 0; i < num_positive_terms; ++i) {
        _inputs[i]->filter_match_spans(docid, match_spans);
    }
}

NearSearchBase::NearSearchBase(Children terms, const TermFieldMatchDataArray& data, uint32_t window,
                               uint32_t num_negative_terms, uint32_t exclusion_distance, bool strict)
    : MultiSearch(std::move(terms)),
      _data_size(data.size()),
      _window(window),
      _num_negative_terms(num_negative_terms),
      _exclusion_distance(exclusion_distance),
      _strict(strict),
      _match_spans(),
      _unpacked_docid(beginId()) {
    // we need at least one positive term
    CHECK(getChildren().size() > _num_negative_terms);
}

NearSearchBase::~NearSearchBase() = default;

void NearSearchBase::visitMembers(vespalib::ObjectVisitor& visitor) const {
    MultiSearch::visitMembers(visitor);
    visit(visitor, "data_size", _data_size);
    visit(visitor, "window", _window);
    visit(visitor, "num_negative_terms", _num_negative_terms);
    visit(visitor, "exclusion_distance", _exclusion_distance);
    visit(visitor, "strict", _strict);
}

void NearSearchBase::seekNext(uint32_t docId) {
    LOGF(debug, "seekNext({})", docId);
    size_t          num_positive_terms = getChildren().size() - _num_negative_terms;
    const Children& terms(getChildren());
    SearchIterator& firstTerm = *terms[0];
    uint32_t        nextId = firstTerm.getDocId();
    while (!isAtEnd(nextId)) {
        LOGF(debug, "Looking for match in document {}.", nextId);
        bool foundHit = true;
        for (uint32_t i = 1; i < num_positive_terms; ++i) {
            SearchIterator& term = *terms[i];
            if (!term.seek(nextId)) {
                LOGF(debug, "Term {} does not occur in document {}.", i, nextId);
                foundHit = false;
                if (term.getDocId() > nextId) {
                    nextId = term.getDocId();
                    LOGF(debug, "Next document in which term {} occurs is {}.", i, nextId);
                } else {
                    ++nextId;
                    LOGF(debug, "Bumping target document to {}.", nextId);
                }
                break;
            }
            LOGF(debug, "Term {} occurs in document {}.", i, nextId);
        }
        if (foundHit) {
            LOGF(debug, "All terms occur in document {}, check for match.", nextId);
            if (match(nextId)) {
                LOGF(debug, "Document {} matches.", nextId);
                break;
            }
            ++nextId;
        }
        if (!isAtEnd(nextId)) {
            LOGF(debug, "Seeking next document that contains term 0, starting at {}.", nextId);
            firstTerm.seek(nextId);
            nextId = firstTerm.getDocId();
            LOGF(debug, "Next document that contains term 0 is {}.", nextId);
        }
    }
    if (isAtEnd(nextId)) {
        LOGF(debug, "Reached end of document list.");
        setAtEnd();
    } else {
        setDocId(nextId);
    }
}

void NearSearchBase::doSeek(uint32_t docId) {
    LOGF(debug, "doSeek({})", docId);
    size_t          num_positive_terms = getChildren().size() - _num_negative_terms;
    const Children& terms(getChildren());
    bool            foundHit = true;
    for (uint32_t i = 0; i < num_positive_terms; ++i) {
        if (!terms[i]->seek(docId)) {
            LOGF(debug, "term {} does not occur in document {}.", i, docId);
            foundHit = false;
            break;
        }
    }
    if (foundHit && match(docId)) {
        LOGF(debug, "Document {} matches.", docId);
        setDocId(docId);
    } else if (_strict) {
        LOGF(debug, "Document {} does not match, seeking next.", docId);
        seekNext(docId);
    }
    if (foundHit || _strict) {
        /*
         * Match data has been unpacked, but (o)near operator or another operator above (e.g. and, sameElement) might
         * not be a match for the query.
         */
        hide_positive_terms_from_ranking();
    }
}

void NearSearchBase::doUnpack(uint32_t docid) {
    MultiSearch::doUnpack(docid);
    if (NearSearchFlags::filter_terms() && docid != _unpacked_docid) {
        _match_spans.clear();
        get_match_spans(docid, _match_spans);
        filter_positive_terms(docid, _match_spans);
    }
    _unpacked_docid = docid;
}

void NearSearchBase::initRange(uint32_t begin, uint32_t end) {
    MultiSearch::initRange(begin, end);
    _unpacked_docid = beginId();
}

NearSearch::NearSearch(Children terms, const TermFieldMatchDataArray& data, uint32_t window,
                       const IElementGapInspector& element_gap_inspector, bool strict)
    : NearSearch(std::move(terms), data, window, 0, 0, element_gap_inspector, strict) {
}

NearSearch::NearSearch(Children terms, const TermFieldMatchDataArray& data, uint32_t window,
                       uint32_t num_negative_terms, uint32_t exclusion_distance,
                       const IElementGapInspector& element_gap_inspector, bool strict)
    : NearSearchBase(std::move(terms), data, window, num_negative_terms, exclusion_distance, strict), _matchers() {
    setup_fields(window, element_gap_inspector, _matchers, data, getChildren().size(), num_negative_terms,
                 exclusion_distance);
}

NearSearch::~NearSearch() = default;

namespace {

struct PosIter {
    using Positions = std::span<const TermFieldMatchDataPosition>;
    using Iterator = Positions::iterator;

    Iterator curPos;
    Iterator endPos;
    Iterator lookahead;

    explicit PosIter(Positions positions) noexcept
        : curPos(positions.begin()), endPos(positions.end()), lookahead(positions.begin()) {}

    bool operator<(const PosIter& other) const {
        // assumes none is at end
        TermFieldMatchDataPositionKey mykey = *curPos;
        TermFieldMatchDataPositionKey otherkey = *other.curPos;
        return mykey < otherkey;
    }
    TermFieldMatchDataPosition get_max_pos(const TermFieldMatchDataPositionKey& last_allowed) {
        if (lookahead < curPos) {
            lookahead = curPos;
        }
        while (lookahead != endPos && !(last_allowed < lookahead->key())) {
            ++lookahead;
        }
        --lookahead;
        return *lookahead;
    }
};

// Helper class to efficiently check if negative terms break windows
// Uses a priority queue to iterate through negative term positions in sorted order
class NegativeTermChecker {
private:
    vespalib::PriorityQueue<PosIter> _queue;
    uint32_t                         _exclusion_distance;
    ElementGap                       _element_gap;

public:
    NegativeTermChecker(uint32_t exclusion_distance, ElementGap element_gap)
        : _queue(), _exclusion_distance(exclusion_distance), _element_gap(element_gap) {}

    bool setup(const TermFieldMatchDataArray& input, size_t num_positive_terms, uint32_t docid) {
        for (size_t i = num_positive_terms; i < input.size(); ++i) {
            const TermFieldMatchData* term = input[i];
            if (term->has_data(docid)) {
                auto positions = term->match_view();
                if (!positions.empty()) {
                    _queue.push(PosIter(positions));
                }
            }
        }
        return !_queue.empty();
    }

    // Check if the window [window_start, window_end] is ok (not broken by negative terms)
    bool check_window(const TermFieldMatchDataPosition& window_start, const TermFieldMatchDataPosition& window_end) {
        while (!_queue.empty()) {
            auto&       front = _queue.front();
            const auto& pos = *front.curPos;
            auto        last_unsafe_after_neg = calc_window_end_pos(pos, _exclusion_distance, _element_gap);
            if (last_unsafe_after_neg < window_start) {
                ++front.curPos;
                if (front.curPos == front.endPos) {
                    _queue.pop_front();
                } else {
                    _queue.adjust();
                }
                continue;
            }
            auto last_unsafe_after_window = calc_window_end_pos(window_end, _exclusion_distance, _element_gap);
            return (last_unsafe_after_window < pos);
        }
        return true;
    }

    TermFieldMatchDataPositionKey max_window_end(const TermFieldMatchDataPosition&    window_end,
                                                 const TermFieldMatchDataPositionKey& last_allowed);

    // no-op window filter for when there are no negative terms
    struct None {
        static constexpr bool check_window(const TermFieldMatchDataPosition&,
                                           const TermFieldMatchDataPosition&) noexcept {
            return true;
        }
        static TermFieldMatchDataPositionKey
        max_window_end(const TermFieldMatchDataPosition&,
                       const TermFieldMatchDataPositionKey& last_allowed) noexcept {
            return last_allowed;
        }
    };
};

TermFieldMatchDataPositionKey NegativeTermChecker::max_window_end(const TermFieldMatchDataPosition&    window_end,
                                                                  const TermFieldMatchDataPositionKey& last_allowed) {
    // This function is only called if check_window has succeeded for same window_end. Any negative terms that limits
    // the expansion of the match span is at least (exclusion distance + 1) positions after window_end.
    if (_queue.empty()) {
        return last_allowed;
    }
    const auto& pos = *_queue.front().curPos;
    if (pos.getElementId() > window_end.getElementId() + 1) {
        // This is an approximation. last_allowed might be in the element following window_end, while pos might be
        // in the next element. Without information about the length of the middle element, this might lead to
        // a too high value for last_allowed when element gap is specified to have a finite value.
        return last_allowed;
    }
    if (pos.getPosition() > _exclusion_distance) {
        TermFieldMatchDataPositionKey avoid_negative_term_window_end(pos.getElementId(),
                                                                     pos.getPosition() - _exclusion_distance - 1);
        return std::min(avoid_negative_term_window_end, last_allowed);
    }
    if (_element_gap.has_value() && pos.getElementId() == window_end.getElementId() + 1) {
        TermFieldMatchDataPositionKey avoid_negative_term_window_end(
            window_end.getElementId(),
            pos.getPosition() + window_end.getElementLen() + _element_gap.value() - _exclusion_distance - 1);
        return std::min(avoid_negative_term_window_end, last_allowed);
    }
    return last_allowed;
}

struct Iterators {
    vespalib::PriorityQueue<PosIter> _queue;
    TermFieldMatchDataPosition       _maxOcc;
    ElementGap                       _element_gap;
    uint32_t                         _field_id;

    Iterators(ElementGap element_gap, uint32_t field_id)
        : _queue(), _maxOcc(), _element_gap(element_gap), _field_id(field_id) {}
    void update(const TermFieldMatchDataPosition& occ) {
        if (_queue.size() == 1 || _maxOcc < occ) {
            _maxOcc = occ;
        }
    }

    void add(const TermFieldMatchData* term) {
        PosIter iter(term->match_view());
        LOG_ASSERT(iter.curPos != iter.endPos);
        _queue.push(iter);
        update(*iter.curPos);
    }

    template <typename MatchResult, typename Filter>
    void match(uint32_t window, MatchResult& match_result, Filter&& filter) {
        for (;;) {
            PosIter& front = _queue.front();
            auto     lastAllowed = calc_window_end_pos(*front.curPos, window, _element_gap);

            if (!(lastAllowed < _maxOcc)) {
                if (filter.check_window(*front.curPos, _maxOcc)) {
                    if constexpr (MatchResult::collect_spans) {
                        auto  adjusted_last_allowed = filter.max_window_end(_maxOcc, lastAllowed);
                        auto& backing_vector = _queue.backing_vector();
                        auto  extended_max_pos = _maxOcc;
                        for (auto& itr : backing_vector) {
                            if (&itr != &front) {
                                extended_max_pos = std::max(extended_max_pos, itr.get_max_pos(adjusted_last_allowed));
                            }
                        }
                        match_result.register_match(MatchSpan(_field_id, *front.curPos, extended_max_pos));
                    } else {
                        match_result.register_match(front.curPos->getElementId());
                    }
                    if constexpr (MatchResult::shortcut_return) {
                        return;
                    }
                }
            }
            do {
                ++front.curPos;
                if (front.curPos == front.endPos) {
                    return;
                }
                lastAllowed = calc_window_end_pos(*front.curPos, window, _element_gap);
            } while (lastAllowed < _maxOcc);

            update(*front.curPos);
            _queue.adjust();
        }
    }
};

} // namespace

template <typename MatchResult> void NearSearch::Matcher::match(uint32_t docId, MatchResult& match_result) {
    Iterators pos(get_element_gap(), field_id());
    uint32_t  num_positive_terms = inputs().size() - num_negative_terms();
    for (uint32_t i = 0; i < num_positive_terms; ++i) {
        const TermFieldMatchData* term = inputs()[i];
        if (!term->has_data(docId) || term->match_view().empty()) {
            LOGF(debug, "No occurrences found for term {}.", i);
            return;
        }
        LOGF(debug, "Got positions iterator for term {}.", i);
        pos.add(term);
    }
    if (num_negative_terms() > 0) {
        NegativeTermChecker filter(exclusion_distance(), get_element_gap());
        if (filter.setup(inputs(), num_positive_terms, docId)) {
            pos.match(window(), match_result, filter);
            return;
        }
    }
    pos.match(window(), match_result, NegativeTermChecker::None());
}

bool NearSearch::match(uint32_t docId) {
    // Retrieve position iterators for each term.
    MultiSearch::doUnpack(docId);
    BoolMatchResult match_result;
    for (size_t i = 0; i < _matchers.size(); ++i) {
        _matchers[i].match(docId, match_result);
        if (match_result.is_match()) {
            return true;
        }
    }
    return false;
}

void NearSearch::get_element_ids(uint32_t docId, std::vector<uint32_t>& element_ids) {
    // Retrieve the elements that matched
    CHECK(element_ids.empty());
    ElementIdMatchResult match_result(element_ids);
    for (auto& matcher : _matchers) {
        matcher.match(docId, match_result);
    }
    match_result.maybe_sort_element_ids();
}

void NearSearch::get_match_spans(uint32_t docid, std::vector<MatchSpan>& match_spans) {
    // Retrieve spans that matched
    CHECK(match_spans.empty());
    SpanMatchResult match_result(match_spans);
    for (auto& matcher : _matchers) {
        matcher.match(docid, match_result);
    }
}

void NearSearch::hide_positive_terms_from_ranking() {
    for (auto& matcher : _matchers) {
        matcher.hide_positive_terms_from_ranking();
    }
}

void NearSearch::filter_positive_terms(uint32_t docid, std::span<const MatchSpan> match_spans) {
    for (auto& matcher : _matchers) {
        matcher.filter_positive_terms(docid, match_spans);
    }
}

ONearSearch::ONearSearch(Children terms, const TermFieldMatchDataArray& data, uint32_t window,
                         const IElementGapInspector& element_gap_inspector, bool strict)
    : ONearSearch(std::move(terms), data, window, 0, 0, element_gap_inspector, strict) {
}

ONearSearch::ONearSearch(Children terms, const TermFieldMatchDataArray& data, uint32_t window,
                         uint32_t num_negative_terms, uint32_t exclusion_distance,
                         const IElementGapInspector& element_gap_inspector, bool strict)
    : NearSearchBase(std::move(terms), data, window, num_negative_terms, exclusion_distance, strict), _matchers() {
    setup_fields(window, element_gap_inspector, _matchers, data, getChildren().size(), num_negative_terms,
                 exclusion_distance);
}

ONearSearch::~ONearSearch() = default;

namespace {

class OnearPosIter {
public:
    using Positions = std::span<const TermFieldMatchDataPosition>;
    using Iterator = Positions::iterator;

private:
    Iterator _cur_pos{};
    Iterator _end_pos{};

public:
    OnearPosIter() = default;
    explicit OnearPosIter(Positions positions) : _cur_pos(positions.begin()), _end_pos(positions.end()) {}

    auto& cur_pos() const noexcept { return _cur_pos; }
    const auto& end_pos() const noexcept { return _end_pos; }

    [[nodiscard]] bool is_at_end() const noexcept { return _cur_pos == _end_pos; }

    auto& operator++() noexcept {
        _cur_pos++;
        return *this;
    }

    const auto& operator*() const { return *_cur_pos; }
};

} // namespace

template <typename MatchResult, typename Filter>
void ONearSearch::Matcher::match_impl(uint32_t docId, MatchResult& match_result, Filter&& filter) {
    uint32_t numTerms = inputs().size() - num_negative_terms();

    // All terms must be in doc.
    for (uint32_t i = 0; i < numTerms; ++i) {
        const TermFieldMatchData* term = inputs()[i];
        if (!term->has_data(docId) || term->match_view().empty()) {
            LOGF(debug, "No occurrences found for term {}.", i);
            return;
        }
        LOGF(debug, "Got positions iterator for term {}.", i);
    }

    const auto& first_term = inputs()[0];
    if (numTerms < 2) {
        for (const auto& pos : first_term->match_view()) {
            if (filter.check_window(pos, pos)) {
                if constexpr (MatchResult::collect_spans) {
                    match_result.register_match(MatchSpan(field_id(), pos, pos));
                } else {
                    match_result.register_match(pos.getElementId());
                }
                if constexpr (MatchResult::shortcut_return) {
                    return;
                }
            }
        }
        return; // 1 term is always near itself
    }

    std::vector<OnearPosIter> pos_iter;
    pos_iter.reserve(numTerms);
    for (uint32_t i = 0; i < numTerms; ++i) {
        const TermFieldMatchData* term = inputs()[i];
        pos_iter.push_back(OnearPosIter(term->match_view()));
    }

    int32_t remain = window();

    TermFieldMatchDataPositionKey curTermPos;
    auto                          lookahead = pos_iter.back().cur_pos();

    // Look for match for every occurrence of the first term.
    for (const auto& first_term_pos : first_term->match_view()) {
        TermFieldMatchDataPositionKey lastAllowed = calc_window_end_pos(first_term_pos, remain, get_element_gap());
        if (lastAllowed < curTermPos) {
            // if we already know that we must seek onwards:
            continue;
        }
        TermFieldMatchDataPositionKey prevTermPos = first_term_pos;
        LOGF(spam, "Looking for match in window [{}:{}, {}:{}].", first_term_pos.getElementId(),
             first_term_pos.getPosition(), lastAllowed.getElementId(), lastAllowed.getPosition());
        for (uint32_t i = 1; i < numTerms; ++i) {
            LOGF(spam, "Forwarding iterator for term {} beyond {}.", i, prevTermPos.getPosition());
            while (!pos_iter[i].is_at_end() && !(prevTermPos < *pos_iter[i])) {
                ++pos_iter[i];
            }
            if (pos_iter[i].is_at_end()) {
                LOGF(debug, "Reached end of occurrences for term {} without matching ONEAR.", i);
                return;
            }
            curTermPos = *pos_iter[i];
            if (lastAllowed < curTermPos) {
                // outside window
                break;
            }
            LOGF(spam, "Current position for term {} is {}.", i, curTermPos.getPosition());
            if (i + 1 == numTerms) {
                if (filter.check_window(first_term_pos, *pos_iter[i])) {
                    LOGF(debug, "ONEAR match found for document {}.", docId);
                    // OK for all terms
                    if constexpr (MatchResult::collect_spans) {
                        auto adjusted_last_allowed = filter.max_window_end(*pos_iter[i], lastAllowed);
                        if (lookahead < pos_iter[i].cur_pos()) {
                            lookahead = pos_iter[i].cur_pos();
                        }
                        while (lookahead != pos_iter[i].end_pos() && !(adjusted_last_allowed < lookahead->key())) {
                            ++lookahead;
                        }
                        --lookahead;
                        match_result.register_match(MatchSpan(field_id(), first_term_pos, *lookahead));
                    } else {
                        match_result.register_match(first_term_pos.getElementId());
                    }
                    if constexpr (MatchResult::shortcut_return) {
                        return;
                    }
                }
                break;
            }
            prevTermPos = curTermPos;
        }
    }
    if constexpr (MatchResult::shortcut_return) {
        LOGF(debug, "No ONEAR match found for document {}.", docId);
    }
}

template <typename MatchResult> void ONearSearch::Matcher::match(uint32_t docId, MatchResult& match_result) {
    size_t num_positive_terms = inputs().size() - num_negative_terms();
    if (num_negative_terms() > 0) {
        NegativeTermChecker filter(exclusion_distance(), get_element_gap());
        if (filter.setup(inputs(), num_positive_terms, docId)) {
            match_impl(docId, match_result, filter);
            return;
        }
    }
    match_impl(docId, match_result, NegativeTermChecker::None());
}

bool ONearSearch::match(uint32_t docId) {
    // Retrieve position iterators for each term.
    MultiSearch::doUnpack(docId);
    BoolMatchResult match_result;
    for (auto& matcher : _matchers) {
        matcher.match(docId, match_result);
        if (match_result.is_match()) {
            return true;
        }
    }
    return false;
}

void ONearSearch::get_element_ids(uint32_t docId, std::vector<uint32_t>& element_ids) {
    // Retrieve the elements that matched
    CHECK(element_ids.empty());
    ElementIdMatchResult match_result(element_ids);
    for (auto& matcher : _matchers) {
        matcher.match(docId, match_result);
    }
    match_result.maybe_sort_element_ids();
}

void ONearSearch::get_match_spans(uint32_t docid, std::vector<MatchSpan>& match_spans) {
    // Retrieve spans that matched
    CHECK(match_spans.empty());
    SpanMatchResult match_result(match_spans);
    for (auto& matcher : _matchers) {
        matcher.match(docid, match_result);
    }
}

void ONearSearch::hide_positive_terms_from_ranking() {
    for (auto& matcher : _matchers) {
        matcher.hide_positive_terms_from_ranking();
    }
}

void ONearSearch::filter_positive_terms(uint32_t docid, std::span<const MatchSpan> match_spans) {
    for (auto& matcher : _matchers) {
        matcher.filter_positive_terms(docid, match_spans);
    }
}

} // namespace search::queryeval
