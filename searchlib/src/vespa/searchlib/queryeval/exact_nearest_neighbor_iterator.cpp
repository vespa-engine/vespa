// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "exact_nearest_neighbor_iterator.h"

#include "blueprint.h"
#include "global_filter.h"
#include "queryeval_stats.h"

#include <vespa/searchlib/common/bitvector.h>
#include <vespa/searchlib/tensor/distance_calculator.h>
#include <vespa/searchlib/tensor/distance_function.h>
#include <vespa/vespalib/util/optimized.h>

#include <optional>

using search::tensor::ITensorAttribute;
using vespalib::eval::CellType;
using vespalib::eval::TypedCells;

namespace search::queryeval {

ExactNearestNeighborIterator::Params::Params(std::shared_ptr<QueryEvalStats>                     stats_in,
                                             fef::TermFieldMatchData&                            tfmd_in,
                                             std::unique_ptr<search::tensor::DistanceCalculator> distance_calc_in,
                                             NearestNeighborDistanceHeap&                        distanceHeap_in,
                                             const GlobalFilter&                                 filter_in)
    : stats(std::move(stats_in)),
      tfmd(tfmd_in),
      distance_calc(std::move(distance_calc_in)),
      distanceHeap(distanceHeap_in),
      filter(filter_in) {
}

ExactNearestNeighborIterator::Params::Params(Params&& rhs) = default;

ExactNearestNeighborIterator::Params::~Params() = default;

/**
 * Search iterator for K nearest neighbor matching.
 * Uses unpack() as feedback mechanism to track which matches actually became hits.
 * Keeps a heap of the K best hit distances.
 * Currently always does brute-force scanning, which is very expensive.
 **/
template <bool strict, bool has_filter, bool has_single_subspace>
class ExactNearestNeighborImpl final : public ExactNearestNeighborIterator {
public:
    explicit ExactNearestNeighborImpl(bool readonly_distance_heap, Params params_in)
        : ExactNearestNeighborIterator(std::move(params_in)),
          _bit_vectors((strict && has_filter) ? params().filter.bit_vectors() : std::nullopt),
          _part_idx(0),
          _lastScore(0.0),
          _readonly_distance_heap(readonly_distance_heap),
          _distance_offset(params().distance_calc->distances_computed()) {}

    ~ExactNearestNeighborImpl() override;

    void initRange(uint32_t begin_id, uint32_t end_id) override {
        ExactNearestNeighborIterator::initRange(begin_id, end_id);
        _part_idx = 0;
    }

    void doSeek(uint32_t docId) override {
        double distanceLimit = params().distanceHeap.distanceLimit();
        if constexpr (strict && has_filter) {
            if (_bit_vectors.has_value()) {
                seek_next_bitvector_hit(docId, distanceLimit);
                return;
            }
        }
        while (__builtin_expect((docId < getEndId()), true)) {
            if ((!has_filter) || params().filter.check(docId)) {
                if (try_match(docId, distanceLimit)) {
                    return;
                }
            }
            if (strict) {
                ++docId;
            } else {
                return;
            }
        }
        setAtEnd();
    }

    void doUnpack(uint32_t docId) override {
        double score = params().distance_calc->function().to_rawscore(_lastScore);
        params().tfmd.setRawScore(docId, score);
        if (!_readonly_distance_heap) {
            params().distanceHeap.used(_lastScore);
        }
    }

    Trinary is_strict() const override { return strict ? Trinary::True : Trinary::False; }

private:
    bool try_match(uint32_t docId, double distanceLimit) {
        double d = computeDistance(docId, distanceLimit);
        if (d <= distanceLimit) {
            _lastScore = d;
            setDocId(docId);
            return true;
        }
        return false;
    }

    bool scan_word(BitWord::Word word, uint32_t base, double distanceLimit) {
        do {
            uint32_t cand = base + vespalib::Optimized::lsbIdx(word);
            word &= word - 1;
            if (try_match(cand, distanceLimit)) {
                return true;
            }
        } while (word != 0);
        return false;
    }

    void seek_next_bitvector_hit(uint32_t docId, double distanceLimit) {
        const uint32_t end = getEndId();
        for (const auto parts = *_bit_vectors; _part_idx < parts.size(); ++_part_idx) {
            const BitVector& bits = *parts[_part_idx];
            uint32_t         first = std::max(docId, bits.getStartIndex());
            uint32_t         limit = std::min(end, bits.size());
            if (first < limit) {
                const auto* words = static_cast<const BitWord::Word*>(bits.getStart());
                uint32_t    index = BitWord::wordNum(first);
                uint32_t    last = BitWord::wordNum(limit - 1);
                auto        word = vespalib::atomic::load_ref_relaxed(words[index]) & ~BitWord::startBits(first);
                for (; index < last; word = vespalib::atomic::load_ref_relaxed(words[++index])) {
                    if ((word != 0) && scan_word(word, index << BitWord::numWordBits(), distanceLimit)) {
                        return;
                    }
                }
                word &= ~BitWord::endBits(limit - 1);
                if ((word != 0) && scan_word(word, last << BitWord::numWordBits(), distanceLimit)) {
                    return;
                }
            }
            if (bits.size() >= end) {
                break;
            }
        }
        setAtEnd();
    }

    double computeDistance(uint32_t docId, double limit) {
        return params().distance_calc->template calc_with_limit<has_single_subspace>(docId, limit);
    }

    std::optional<GlobalFilter::BitVectorSpan> _bit_vectors;
    size_t                                     _part_idx;
    double     _lastScore;
    const bool _readonly_distance_heap;
    size_t     _distance_offset;
};

template <bool strict, bool has_filter, bool has_single_subspace>
ExactNearestNeighborImpl<strict, has_filter, has_single_subspace>::~ExactNearestNeighborImpl() {
    if (params().stats) {
        params().stats->add_to_exact_nns_distances_computed(params().distance_calc->distances_computed() -
                                                            _distance_offset);
    }
}

namespace {

template <bool strict, bool has_filter>
std::unique_ptr<ExactNearestNeighborIterator> resolve_single_subspace(bool readonly_distance_heap,
                                                                      ExactNearestNeighborIterator::Params params) {
    if (params.distance_calc->has_single_subspace()) {
        using NNI = ExactNearestNeighborImpl<strict, has_filter, true>;
        return std::make_unique<NNI>(readonly_distance_heap, std::move(params));
    } else {
        using NNI = ExactNearestNeighborImpl<strict, has_filter, false>;
        return std::make_unique<NNI>(readonly_distance_heap, std::move(params));
    }
}

template <bool has_filter>
std::unique_ptr<ExactNearestNeighborIterator> resolve_strict(bool strict, bool readonly_distance_heap,
                                                             ExactNearestNeighborIterator::Params params) {
    if (strict) {
        return resolve_single_subspace<true, has_filter>(readonly_distance_heap, std::move(params));
    } else {
        return resolve_single_subspace<false, has_filter>(readonly_distance_heap, std::move(params));
    }
}

} // namespace

std::unique_ptr<ExactNearestNeighborIterator> ExactNearestNeighborIterator::create(
    std::shared_ptr<QueryEvalStats> stats, bool strict, fef::TermFieldMatchData& tfmd,
    std::unique_ptr<search::tensor::DistanceCalculator> distance_calc, NearestNeighborDistanceHeap& distanceHeap,
    const GlobalFilter& filter, bool readonly_distance_heap) {
    Params params(std::move(stats), tfmd, std::move(distance_calc), distanceHeap, filter);
    if (filter.is_active()) {
        return resolve_strict<true>(strict, readonly_distance_heap, std::move(params));
    } else {
        return resolve_strict<false>(strict, readonly_distance_heap, std::move(params));
    }
}

} // namespace search::queryeval
