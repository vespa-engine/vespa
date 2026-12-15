// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "sparse_tensor_wand_search.h"

#include "wand/wand_parts.h"

#include <vespa/eval/eval/fast_value.h>
#include <vespa/eval/eval/fast_value_index.h>
#include <vespa/eval/eval/function.h>
#include <vespa/eval/eval/node_types.h>
#include <vespa/eval/eval/value.h>
#include <vespa/eval/eval/value_type.h>
#include <vespa/searchlib/tensor/i_tensor_attribute.h>
#include <vespa/searchlib/tensor/serialized_tensor_ref.h>
#include <vespa/vespalib/util/left_right_heap.h>
#include <vespa/vespalib/util/typify.h>

#include <algorithm>
#include <cassert>
#include <cmath>
#include <functional>
#include <limits>
#include <optional>
#include <queue>
#include <type_traits>
#include <utility>
#include <vector>

using search::tensor::ITensorAttribute;
using search::tensor::SerializedTensorRef;
using vespalib::string_id;
using vespalib::typify_invoke;
using vespalib::eval::CellType;
using vespalib::eval::FastAddrMap;
using vespalib::eval::FastValueBuilderFactory;
using vespalib::eval::FastValueIndex;
using vespalib::eval::Function;
using vespalib::eval::InterpretedFunction;
using vespalib::eval::NodeTypes;
using vespalib::eval::TypedCells;
using vespalib::eval::TypifyCellType;
using vespalib::eval::Value;
using vespalib::eval::ValueType;

namespace search::queryeval {

namespace {

const FastAddrMap* as_fast_map(const Value::Index& index) {
    const auto* fast_index = dynamic_cast<const FastValueIndex*>(&index);
    return (fast_index != nullptr) ? &fast_index->map : nullptr;
}

struct ConvertCells {
    template <typename CT, typename DST> static void invoke(TypedCells cells, std::vector<DST>& dst) {
        auto src = cells.typify<CT>();
        dst.assign(src.begin(), src.end());
    }
};

// The dot product, and (only when tracked) whether any document label is a query label.
struct DotProductResult {
    double sum = 0.0;
    bool   found = false;
};

// document labels are stored in subspace order
template <bool track_match, typename QT, typename CT>
DotProductResult calc_dot_product(const FastAddrMap& query_map, const QT* query_cells,
                                  std::span<const string_id> labels, const CT* cells) {
    DotProductResult result;
    for (size_t i = 0; i < labels.size(); ++i) {
        auto query_subspace = query_map.lookup_singledim(labels[i]);
        if (query_subspace != FastAddrMap::npos()) {
            result.sum += query_cells[query_subspace] * cells[i];
            if constexpr (track_match) {
                result.found = true;
            }
        }
    }
    return result;
}

// fallback for document tensors that are not fast values
template <bool track_match, typename QT, typename CT>
DotProductResult calc_dot_product(const FastAddrMap& query_map, const QT* query_cells, const Value::Index& doc_index,
                                  const CT* cells) {
    DotProductResult result;
    string_id        label;
    string_id*       label_ptr = &label;
    size_t           doc_subspace = 0;
    auto             view = doc_index.create_view({});
    view->lookup({});
    while (view->next_result({&label_ptr, 1}, doc_subspace)) {
        auto query_subspace = query_map.lookup_singledim(label);
        if (query_subspace != FastAddrMap::npos()) {
            result.sum += query_cells[query_subspace] * cells[doc_subspace];
            if constexpr (track_match) {
                result.found = true;
            }
        }
    }
    return result;
}

template <bool track_match> struct CalcDotProduct {
    template <typename CT, typename DocLabels>
    static DotProductResult invoke(const FastAddrMap& query_map, const std::vector<double>& query_cells,
                                   const std::vector<float>& query_float_cells, const DocLabels& doc_labels,
                                   TypedCells doc_cells) {
        const CT* cells = doc_cells.typify<CT>().data();
        if constexpr (std::is_same_v<CT, float>) {
            // multiply float cells directly when both query and document cells are float
            if (!query_float_cells.empty()) {
                return calc_dot_product<track_match>(query_map, query_float_cells.data(), doc_labels, cells);
            }
        }
        return calc_dot_product<track_match>(query_map, query_cells.data(), doc_labels, cells);
    }
};

/**
 * Document tensor access by reference to a value (fast-rank attributes and streaming search).
 */
class TensorRefAccess {
    const ITensorAttribute& _attr;

public:
    explicit TensorRefAccess(const ITensorAttribute& attr) : _attr(attr) {}
    const Value& get(uint32_t docid) const { return _attr.get_tensor_ref(docid); }
};

/**
 * Document tensor access by reference to the serialized tensor (labels and cells) in a tensor buffer store.
 */
class SerializedTensorRefAccess {
    const ITensorAttribute& _attr;

public:
    explicit SerializedTensorRefAccess(const ITensorAttribute& attr) : _attr(attr) {}
    SerializedTensorRef get(uint32_t docid) const { return _attr.get_serialized_tensor_ref(docid); }
};

/**
 * Scores documents by calculating the dot product directly.
 */
template <typename DocAccess> class DirectScorer {
    DocAccess                     _doc_access;
    const SparseTensorDotProduct& _dot_product;

public:
    DirectScorer(const ITensorAttribute& attr, const SparseTensorDotProduct& dot_product)
        : _doc_access(attr), _dot_product(dot_product) {}
    double score(uint32_t docid) { return _dot_product.eval(_doc_access.get(docid)); }
};

/**
 * Scores documents by evaluating the dot product with an interpreted function (fast-rank attributes).
 */
class InterpretedScorer {
    TensorRefAccess                   _doc_access;
    InterpretedSparseTensorDotProduct _dot_product;

public:
    InterpretedScorer(const ITensorAttribute& attr, const InterpretedFunction& dot_product, const Value& query_tensor)
        : _doc_access(attr), _dot_product(dot_product, query_tensor) {}
    double score(uint32_t docid) { return _dot_product.eval(_doc_access.get(docid)); }
};

/**
 * Sums the positive values Huffman style: repeatedly add the two smallest
 * values, to minimize the accumulated rounding error.
 */
double huffman_sum_positive(const std::vector<double>& values) {
    std::priority_queue<double, std::vector<double>, std::greater<>> heap;
    for (double value : values) {
        if (value > 0.0) {
            heap.push(value);
        }
    }
    if (heap.empty()) {
        return 0.0;
    }
    while (heap.size() > 1) {
        double a = heap.top();
        heap.pop();
        double b = heap.top();
        heap.pop();
        heap.push(a + b);
    }
    return heap.top();
}

/**
 * Scans all documents, scoring each of them.
 */
template <bool strict, typename Scorer> class SparseTensorWandSearchImpl final : public SparseTensorWandSearch {
    fef::TermFieldMatchData& _tfmd;
    Scorer                   _scorer;
    const MatchParams        _match_params;
    std::vector<double>      _local_scores;
    const bool               _readonly_scores_heap;
    double                   _last_score;

    double score(uint32_t docid) { return _scorer.score(docid); }

public:
    template <typename... ScorerArgs>
    SparseTensorWandSearchImpl(fef::TermFieldMatchData& tfmd, const MatchParams& match_params,
                               bool readonly_scores_heap, ScorerArgs&&... scorer_args)
        : _tfmd(tfmd),
          _scorer(std::forward<ScorerArgs>(scorer_args)...),
          _match_params(match_params),
          _local_scores(),
          _readonly_scores_heap(readonly_scores_heap),
          _last_score(0.0) {
        _local_scores.reserve(_match_params.scoresAdjustFrequency);
    }

    void doSeek(uint32_t docid) override {
        double threshold = _match_params.scores.getMinScore();
        while (__builtin_expect((docid < getEndId()), true)) {
            double s = score(docid);
            if (s > threshold) {
                _last_score = s;
                setDocId(docid);
                return;
            }
            if (strict) {
                ++docid;
            } else {
                return;
            }
        }
        setAtEnd();
    }

    void doUnpack(uint32_t docid) override {
        _tfmd.setRawScore(docid, _last_score);
        if (!_readonly_scores_heap) {
            _local_scores.push_back(_last_score);
            if (_local_scores.size() == _match_params.scoresAdjustFrequency) {
                _match_params.scores.adjust(_local_scores);
                _local_scores.clear();
            }
        }
    }

    Trinary is_strict() const override { return strict ? Trinary::True : Trinary::False; }
};

/**
 * The docid posting lists of the query labels, as terms for wand::Algorithm.
 * The score of a term is its contribution to the dot product (query cell * posting weight),
 * and its max score is an upper bound of that, calculated from the min/max posting weight.
 * Terms are ordered like wand::MaxSkipOrder, so the most valuable terms are checked first.
 *
 * Posting weights and query weights are finite floats (see TensorPostingAttribute and
 * SparseTensorWandBlueprint), so each product of a query weight and a posting weight is exact in double,
 * and all products and sums are finite and (unless zero) far from the limits of double.
 *
 * Scores are converted to scaled 64-bit integers, so the sums done by the WAND algorithm are exact:
 * - The score range (sum of positive upper bounds, minus sum of negative lower bounds) is scaled to
 *   span score_range (2^62). Term scores and max scores are rounded up.
 * - Converted thresholds are clamped to max_threshold (just below 2^63), which is above any sum of
 *   term scores.
 * Since rounding is monotonic, each term score is at most the max score of its term.
 *
 * The integer values used by the WAND algorithm (sums of max scores, partial score sums, and the
 * differences between max scores and term scores) are all within the scaled score range, which may
 * exceed score_range only slightly (rounding in double, and rounding up by at most one unit per term),
 * so they stay far below 2^63 in absolute value and cannot overflow. score_range is the largest power
 * of 2 that leaves room for this, and for max_threshold above it.
 */
class PostingTerms {
    std::vector<uint32_t>                     _docid; // current docid of each term (as seen by the algorithm)
    std::vector<int64_t>                      _max_score;
    std::vector<float>                        _query_weight;
    std::vector<DocidWithFloatWeightIterator> _children;
    double                                    _scale; // conversion factor from double to integer scores
    int64_t                                   _slack; // integer slack for float posting weight rounding

    // docids at or after this are reported as endDocId
    uint32_t _end_id = endDocId;

    static constexpr double score_range = 0x1.0p62;
    // largest double below 2^63, so it converts to int64_t. Also far above score_range plus the
    // rounding slack, so the clamped threshold is never reached by any sum of term scores.
    static constexpr double max_threshold = 0x1.fffffffffffffp62;
    static_assert(max_threshold < 0x1.0p63 && max_threshold > score_range * 1.5);
    // 2^-22 of score_range = 2^40, large enough to cover the amount by which the
    // scaled exact score may exceed the integer score sum. Each contribution is within the bounds of
    // its term, so the scaled contributions sum to at most 2^62 in absolute value. The integer score
    // sum is never lower than the scaled posting score sum, since term scores are rounded up.
    // The exact score may be higher than that because of:
    // - double query and document cells rounded to the nearest float query weight and posting
    //   weight; at most 2^-24 relative each, so at most 2^-23 * 2^62 = 2^39 in total.
    // - float query cells times float document cells, which the exact score rounds to float;
    //   at most 2^-24 relative each, so at most 2^-24 * 2^62 = 2^38 in total.
    //   (the posting score multiplies them exactly as doubles)
    // - scaling and summation order in double: at most 2^16 * 2^-52 * 2^62 = 2^26.
    // Only one of the first two applies (cell types are the same for query and document), so the
    // total stays just above 2^39, about 2x below the slack.
    // Cell values outside the normal float range are not covered (they are capped or lose precision
    // when converted to float), so documents with such cells may be missed.
    static constexpr int64_t rounding_slack = static_cast<int64_t>(score_range * 0x1.0p-22);

public:
    PostingTerms(std::vector<DocidWithFloatWeightIterator> postings, const std::vector<float>& query_weights,
                 uint32_t docid_limit);
    PostingTerms(const PostingTerms&) = delete;
    PostingTerms& operator=(const PostingTerms&) = delete;
    ~PostingTerms();

    // interface used by wand::Algorithm and wand::DualHeap
    uint32_t* docId() noexcept { return _docid.data(); }
    uint32_t& docId(wand::ref_t ref) noexcept { return _docid[ref]; }
    int64_t maxScore(wand::ref_t ref) const noexcept { return _max_score[ref]; }
    size_t size() const noexcept { return _children.size(); }
    uint32_t seek(wand::ref_t ref, uint32_t docid) noexcept {
        _children[ref].linearSeek(docid);
        return get_docid(ref);
    }
    PostingTerms& iteratorPack() noexcept { return *this; }
    void initRange(uint32_t begin, uint32_t end) {
        _end_id = end;
        for (auto& child : _children) {
            child.lower_bound(begin);
        }
    }
    // docids at or after the end of the range are reported as endDocId, so the WAND algorithm
    // drops the term instead of looking for candidates outside the range.
    uint32_t get_docid(wand::ref_t ref) const noexcept {
        if (_children[ref].valid()) [[likely]] {
            uint32_t docid = _children[ref].getKey();
            if (docid < _end_id) [[likely]] {
                return docid;
            }
        }
        return endDocId;
    }

    // Integer bound used by the WAND checks for the given (non-negative) score threshold.
    // Term scores and max scores are rounded up, so the integer sums are never below the
    // scaled posting score sum. The posting weights are float (possibly rounded from double
    // tensor cells), and the exact score is summed in a different order, so the bound is
    // lowered by a small slack to avoid losing hits close to the threshold.
    // The threshold may be far above the max score (initial score threshold from the query,
    // or max double when not tracking any hits), so it is clamped to max_threshold.
    int64_t converted_threshold(double threshold) const noexcept {
        double scaled = threshold * _scale;
        if (!(scaled < max_threshold)) { // also catches NaN
            scaled = max_threshold;
        }
        if (!(scaled > 0.0)) {
            return 0;
        }
        int64_t cvt = static_cast<int64_t>(std::floor(scaled));
        return std::max(cvt - _slack, int64_t(0));
    }

    // contribution to the dot product from the given term (positioned at the current candidate),
    // scaled and rounded up. Computed the same way as the max score, so it is never above that.
    // (the product of the float weights is exact in double)
    int64_t term_score(wand::ref_t ref) const noexcept {
        double product = double(_query_weight[ref]) * _children[ref].getData();
        return static_cast<int64_t>(std::ceil(product * _scale));
    }
};

/**
 * Scorer for wand::Algorithm using the weights in the posting lists.
 */
struct PostingScorer {
    static int64_t calculateScore(const PostingTerms& terms, wand::ref_t ref, uint32_t) noexcept {
        return terms.term_score(ref);
    }
};

PostingTerms::PostingTerms(std::vector<DocidWithFloatWeightIterator> postings,
                           const std::vector<float>& query_weights, uint32_t docid_limit)
    : _docid(), _max_score(), _query_weight(), _children(), _scale(1.0), _slack(0) {
    assert(query_weights.size() == postings.size());
    static_assert(SparseTensorWandSearch::max_postings == std::numeric_limits<wand::ref_t>::max());
    assert(postings.size() <= SparseTensorWandSearch::max_postings);
    size_t              num_terms = postings.size();
    std::vector<double> upper_bounds, negated_lower_bounds, est_hits;
    upper_bounds.reserve(num_terms);
    negated_lower_bounds.reserve(num_terms);
    est_hits.reserve(num_terms);
    double est_num_docs = std::max(1.0, docid_limit - 1.0);
    // posting lists are always btrees here, so the min/max weight aggregates are available
    for (uint32_t ref = 0; ref < num_terms; ++ref) {
        const auto& aggr = postings[ref].getAggregated();
        double      qw = query_weights[ref];
        // the largest and smallest qw * w for any document weight w in [min, max] (exact in double).
        // a term that can only lower the score never helps a document pass the threshold.
        double upper_bound = (qw >= 0.0) ? qw * aggr.getMax() : qw * aggr.getMin();
        double lower_bound = (qw >= 0.0) ? qw * aggr.getMin() : qw * aggr.getMax();
        upper_bounds.push_back(std::max(upper_bound, 0.0));
        negated_lower_bounds.push_back(std::max(-lower_bound, 0.0));
        size_t size = postings[ref].size();
        est_hits.push_back(size);
        est_num_docs = std::max(est_num_docs, double(size));
    }
    // a document can match any subset of the terms, so only positive contributions raise the max score
    // and only negative contributions lower the min score.
    double range = huffman_sum_positive(upper_bounds) + huffman_sum_positive(negated_lower_bounds);
    // map the score range onto score_range. if all contributions are zero (range is 0) any scale works;
    // keep 1.0 and no slack. a non-zero range is at least the smallest product of two float subnormals
    // (2^-298), so the scale is always finite.
    if (range > 0.0) {
        _scale = score_range / range;
        _slack = rounding_slack;
    }
    std::vector<int64_t> max_scores;
    max_scores.reserve(num_terms);
    for (uint32_t ref = 0; ref < num_terms; ++ref) {
        max_scores.push_back(static_cast<int64_t>(std::ceil(upper_bounds[ref] * _scale)));
    }
    std::vector<uint32_t> order(num_terms);
    for (uint32_t ref = 0; ref < order.size(); ++ref) {
        order[ref] = ref;
    }
    auto skip_value = [&](uint32_t ref) noexcept {
        double p_hit = est_hits[ref] / est_num_docs;
        double p_not_hit = 1.0 - p_hit;
        return p_not_hit * max_scores[ref];
    };
    std::stable_sort(order.begin(), order.end(),
                     [&](uint32_t a, uint32_t b) { return skip_value(a) > skip_value(b); });
    _docid.reserve(num_terms);
    _max_score.reserve(num_terms);
    _query_weight.reserve(num_terms);
    _children.reserve(num_terms);
    for (uint32_t ref : order) {
        _children.push_back(std::move(postings[ref]));
        _max_score.push_back(max_scores[ref]);
        _query_weight.push_back(query_weights[ref]);
        _docid.push_back(get_docid(_children.size() - 1));
    }
}

PostingTerms::~PostingTerms() = default;

/**
 * Iterator using the WAND algorithm (see wand::Algorithm) on the posting lists of the query labels,
 * like the parallel WAND iterator does. When strict, candidates are found using an upper bound of the
 * contribution from each posting list; when not strict, the sought document is the only candidate, and it
 * is first checked against the upper bounds of the posting lists containing it. Candidates are then checked
 * using the weights in the posting lists (with early exit when the remaining upper bounds cannot reach the
 * threshold). Only candidates passing that check are scored using the document tensor, and that exact score
 * decides whether the candidate is a hit.
 *
 * The posting scores are converted to scaled 64-bit integers (see PostingTerms), so the sums done by the
 * WAND algorithm are exact. Since the float posting weights may differ slightly from the exact score,
 * the checks are done against the threshold lowered by a small slack (see PostingTerms::converted_threshold).
 */
template <bool strict, typename Scorer, typename FutureHeap, typename PastHeap>
class SparseTensorWandPostingSearch final : public SparseTensorWandSearch {
    using Heaps = wand::DualHeap<FutureHeap, PastHeap>;

    fef::TermFieldMatchData& _tfmd;
    Scorer                   _scorer;
    PostingTerms             _terms;
    Heaps                    _heaps;
    wand::Algorithm          _algo;
    const MatchParams        _match_params;
    std::vector<double>      _local_scores;
    const bool               _readonly_scores_heap;
    double                   _last_score;

public:
    template <typename... ScorerArgs>
    SparseTensorWandPostingSearch(fef::TermFieldMatchData& tfmd, std::vector<DocidWithFloatWeightIterator> postings,
                                  const std::vector<float>& query_weights, const MatchParams& match_params,
                                  bool readonly_scores_heap, ScorerArgs&&... scorer_args)
        : _tfmd(tfmd),
          _scorer(std::forward<ScorerArgs>(scorer_args)...),
          _terms(std::move(postings), query_weights, match_params.docid_limit),
          _heaps(wand::DocIdOrder(_terms.docId()), _terms.size()),
          _algo(),
          _match_params(match_params),
          _local_scores(),
          _readonly_scores_heap(readonly_scores_heap),
          _last_score(0.0) {
        _local_scores.reserve(_match_params.scoresAdjustFrequency);
    }

    void initRange(uint32_t begin_id, uint32_t end_id) override {
        SparseTensorWandSearch::initRange(begin_id, end_id);
        _algo.init_range(_terms, _heaps, begin_id, end_id);
    }

private:
    // Whether the current candidate passes the check using the weights in the posting lists, and its
    // exact score is above the threshold. check_score may stop early when the partial score is above
    // the bound, so the remaining terms are included before comparing with the bound.
    template <typename AboveBound> bool check_candidate(double threshold, AboveBound&& above_bound) {
        if (_algo.check_score(_terms, _heaps, PostingScorer(), above_bound) &&
            above_bound(_algo.get_full_score(_terms, _heaps, PostingScorer())))
        {
            uint32_t candidate = _algo.get_candidate();
            double   s = _scorer.score(candidate);
            if (s > threshold) {
                _last_score = s;
                setDocId(candidate);
                return true;
            }
        }
        return false;
    }

    template <typename AboveBound> void seek_strict(uint32_t docid, double threshold, AboveBound&& above_bound) {
        _algo.set_candidate(_terms, _heaps, docid);
        while (_algo.solve_wand_constraint(_terms, _heaps, above_bound)) {
            // the candidate is always inside the range, since PostingTerms reports docids at or
            // after the end of the range as endDocId.
            uint32_t candidate = _algo.get_candidate();
            if (check_candidate(threshold, above_bound)) {
                return;
            }
            _algo.set_candidate(_terms, _heaps, candidate + 1);
        }
        setAtEnd();
    }

    template <typename AboveBound> void seek_unstrict(uint32_t docid, double threshold, AboveBound&& above_bound) {
        if (docid > _algo.get_candidate()) {
            _algo.set_candidate(_terms, _heaps, docid);
            if (_algo.check_wand_constraint(_terms, _heaps, above_bound)) {
                check_candidate(threshold, above_bound);
            }
        }
    }

public:
    void doSeek(uint32_t docid) override {
        double threshold = _match_params.scores.getMinScore();
        // the threshold is never negative here, and a document can only score above it
        // if at least one of its posting lists has a positive upper bound.
        int64_t bound = _terms.converted_threshold(threshold);
        auto    above_bound = [bound](int64_t upper_bound) noexcept { return upper_bound > bound; };
        if constexpr (strict) {
            seek_strict(docid, threshold, above_bound);
        } else {
            seek_unstrict(docid, threshold, above_bound);
        }
    }

    void doUnpack(uint32_t docid) override {
        _tfmd.setRawScore(docid, _last_score);
        if (!_readonly_scores_heap) {
            _local_scores.push_back(_last_score);
            if (_local_scores.size() == _match_params.scoresAdjustFrequency) {
                _match_params.scores.adjust(_local_scores);
                _local_scores.clear();
            }
        }
    }

    Trinary is_strict() const override { return strict ? Trinary::True : Trinary::False; }
};

template <typename Scorer, typename... ScorerArgs>
std::unique_ptr<SearchIterator> create_with_scorer(bool strict, fef::TermFieldMatchData& tfmd,
                                                   const SparseTensorWandSearch::MatchParams& match_params,
                                                   bool readonly_scores_heap, ScorerArgs&&... scorer_args) {
    if (strict) {
        return std::make_unique<SparseTensorWandSearchImpl<true, Scorer>>(tfmd, match_params, readonly_scores_heap,
                                                                          std::forward<ScorerArgs>(scorer_args)...);
    } else {
        return std::make_unique<SparseTensorWandSearchImpl<false, Scorer>>(tfmd, match_params, readonly_scores_heap,
                                                                           std::forward<ScorerArgs>(scorer_args)...);
    }
}

template <bool strict, typename Scorer, typename... ScorerArgs>
std::unique_ptr<SearchIterator>
create_with_postings_and_scorer(fef::TermFieldMatchData& tfmd, std::vector<DocidWithFloatWeightIterator> postings,
                                const std::vector<float>&                  query_weights,
                                const SparseTensorWandSearch::MatchParams& match_params, bool readonly_scores_heap,
                                ScorerArgs&&... scorer_args) {
    // same choice of heap implementation as for parallel wand
    if (postings.size() < 128) {
        return std::make_unique<
            SparseTensorWandPostingSearch<strict, Scorer, vespalib::LeftArrayHeap, vespalib::RightArrayHeap>>(
            tfmd, std::move(postings), query_weights, match_params, readonly_scores_heap,
            std::forward<ScorerArgs>(scorer_args)...);
    }
    return std::make_unique<SparseTensorWandPostingSearch<strict, Scorer, vespalib::LeftHeap, vespalib::RightHeap>>(
        tfmd, std::move(postings), query_weights, match_params, readonly_scores_heap,
        std::forward<ScorerArgs>(scorer_args)...);
}

template <typename Scorer, typename... ScorerArgs>
std::unique_ptr<SearchIterator> select_strict_with_postings_and_scorer(
    bool strict, fef::TermFieldMatchData& tfmd, std::vector<DocidWithFloatWeightIterator> postings,
    const std::vector<float>& query_weights, const SparseTensorWandSearch::MatchParams& match_params,
    bool readonly_scores_heap, ScorerArgs&&... scorer_args) {
    if (strict) {
        return create_with_postings_and_scorer<true, Scorer>(tfmd, std::move(postings), query_weights, match_params,
                                                             readonly_scores_heap,
                                                             std::forward<ScorerArgs>(scorer_args)...);
    }
    return create_with_postings_and_scorer<false, Scorer>(tfmd, std::move(postings), query_weights, match_params,
                                                          readonly_scores_heap,
                                                          std::forward<ScorerArgs>(scorer_args)...);
}

} // namespace

SparseTensorDotProduct::SparseTensorDotProduct(const Value& query_tensor)
    : _query_copy(), _query_map(as_fast_map(query_tensor.index())), _query_cells(), _query_float_cells() {
    const Value* query = &query_tensor;
    if (_query_map == nullptr) {
        _query_copy = FastValueBuilderFactory::get().copy(query_tensor);
        query = _query_copy.get();
        _query_map = as_fast_map(query->index());
    }
    auto cells = query->cells();
    typify_invoke<1, TypifyCellType, ConvertCells>(cells.type, cells, _query_cells);
    if (cells.type == CellType::FLOAT) {
        typify_invoke<1, TypifyCellType, ConvertCells>(cells.type, cells, _query_float_cells);
    }
}

SparseTensorDotProduct::~SparseTensorDotProduct() = default;

namespace {

template <bool track_match>
DotProductResult calc(const FastAddrMap& query_map, const std::vector<double>& query_cells,
                      const std::vector<float>& query_float_cells, const Value& doc_tensor) {
    auto doc_cells = doc_tensor.cells();
    if (const auto* doc_map = as_fast_map(doc_tensor.index())) [[likely]] {
        std::span<const string_id> labels(doc_map->labels().data(), doc_map->size());
        return typify_invoke<1, TypifyCellType, CalcDotProduct<track_match>>(doc_cells.type, query_map, query_cells,
                                                                             query_float_cells, labels, doc_cells);
    }
    return typify_invoke<1, TypifyCellType, CalcDotProduct<track_match>>(
        doc_cells.type, query_map, query_cells, query_float_cells, doc_tensor.index(), doc_cells);
}

template <bool track_match>
DotProductResult calc(const FastAddrMap& query_map, const std::vector<double>& query_cells,
                      const std::vector<float>& query_float_cells, const SerializedTensorRef& doc_tensor) {
    const auto& vectors = doc_tensor.get_vectors();
    if (vectors.subspaces() == 0) {
        return {};
    }
    // each subspace has exactly one cell, so the cells of all subspaces are stored contiguously
    auto       first = vectors.cells(0);
    TypedCells doc_cells(first.data, first.type, vectors.subspaces());
    return typify_invoke<1, TypifyCellType, CalcDotProduct<track_match>>(
        doc_cells.type, query_map, query_cells, query_float_cells, doc_tensor.get_labels(), doc_cells);
}

std::optional<double> as_optional(DotProductResult result) noexcept {
    return result.found ? std::optional<double>(result.sum) : std::nullopt;
}

} // namespace

double SparseTensorDotProduct::eval(const Value& doc_tensor) const {
    return calc<false>(*_query_map, _query_cells, _query_float_cells, doc_tensor).sum;
}

double SparseTensorDotProduct::eval(const SerializedTensorRef& doc_tensor) const {
    return calc<false>(*_query_map, _query_cells, _query_float_cells, doc_tensor).sum;
}

std::optional<double> SparseTensorDotProduct::eval_if_match(const Value& doc_tensor) const {
    return as_optional(calc<true>(*_query_map, _query_cells, _query_float_cells, doc_tensor));
}

std::optional<double> SparseTensorDotProduct::eval_if_match(const SerializedTensorRef& doc_tensor) const {
    return as_optional(calc<true>(*_query_map, _query_cells, _query_float_cells, doc_tensor));
}

InterpretedSparseTensorDotProduct::InterpretedSparseTensorDotProduct(const InterpretedFunction& function,
                                                                     const Value&               query_tensor)
    : _function(function), _ctx(function), _params(query_tensor) {
}

InterpretedSparseTensorDotProduct::~InterpretedSparseTensorDotProduct() = default;

bool SparseTensorWandSearch::is_supported_type(const ValueType& type) {
    return type.is_sparse() && (type.count_mapped_dimensions() == 1);
}

std::unique_ptr<InterpretedFunction> SparseTensorWandSearch::make_dot_product(const ValueType& type) {
    auto      function = Function::parse({"a", "b"}, "reduce(join(a,b,f(x,y)(x*y)),sum)");
    NodeTypes types(*function, {type, type});
    return std::make_unique<InterpretedFunction>(FastValueBuilderFactory::get(), *function, types);
}

std::unique_ptr<SearchIterator> SparseTensorWandSearch::create(bool strict, fef::TermFieldMatchData& tfmd,
                                                               const ITensorAttribute&       attr_tensor,
                                                               const SparseTensorDotProduct& dot_product,
                                                               const MatchParams&            match_params,
                                                               bool                          readonly_scores_heap) {
    if (attr_tensor.supports_get_tensor_ref()) {
        return create_with_scorer<DirectScorer<TensorRefAccess>>(strict, tfmd, match_params, readonly_scores_heap,
                                                                 attr_tensor, dot_product);
    }
    return create_with_scorer<DirectScorer<SerializedTensorRefAccess>>(
        strict, tfmd, match_params, readonly_scores_heap, attr_tensor, dot_product);
}

std::unique_ptr<SearchIterator>
SparseTensorWandSearch::create(bool strict, fef::TermFieldMatchData& tfmd, const ITensorAttribute& attr_tensor,
                               const InterpretedFunction& dot_product, const Value& query_tensor,
                               const MatchParams& match_params, bool readonly_scores_heap) {
    return create_with_scorer<InterpretedScorer>(strict, tfmd, match_params, readonly_scores_heap, attr_tensor,
                                                 dot_product, query_tensor);
}

std::unique_ptr<SearchIterator> SparseTensorWandSearch::create_with_postings(
    bool strict, fef::TermFieldMatchData& tfmd, const ITensorAttribute& attr_tensor,
    const SparseTensorDotProduct& dot_product, const MatchParams& match_params, bool readonly_scores_heap,
    std::vector<DocidWithFloatWeightIterator> postings, std::vector<float> query_weights) {
    if (attr_tensor.supports_get_tensor_ref()) {
        return select_strict_with_postings_and_scorer<DirectScorer<TensorRefAccess>>(
            strict, tfmd, std::move(postings), std::move(query_weights), match_params, readonly_scores_heap,
            attr_tensor, dot_product);
    }
    return select_strict_with_postings_and_scorer<DirectScorer<SerializedTensorRefAccess>>(
        strict, tfmd, std::move(postings), std::move(query_weights), match_params, readonly_scores_heap, attr_tensor,
        dot_product);
}

std::unique_ptr<SearchIterator> SparseTensorWandSearch::create_with_postings(
    bool strict, fef::TermFieldMatchData& tfmd, const ITensorAttribute& attr_tensor,
    const InterpretedFunction& dot_product, const Value& query_tensor, const MatchParams& match_params,
    bool readonly_scores_heap, std::vector<DocidWithFloatWeightIterator> postings, std::vector<float> query_weights) {
    return select_strict_with_postings_and_scorer<InterpretedScorer>(
        strict, tfmd, std::move(postings), std::move(query_weights), match_params, readonly_scores_heap, attr_tensor,
        dot_product, query_tensor);
}

} // namespace search::queryeval
