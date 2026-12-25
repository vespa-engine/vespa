// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
#pragma once

#include "blueprint.h"
#include "lazy_filter.h"
#include "nearest_neighbor_distance_heap.h"
#include "queryeval_stats.h"

#include <vespa/searchlib/tensor/distance_calculator.h>
#include <vespa/searchlib/tensor/distance_function.h>
#include <vespa/searchlib/tensor/nearest_neighbor_index.h>

#include <optional>

namespace search::tensor {
class ITensorAttribute;
}
namespace vespalib::eval {
struct Value;
}

namespace search::queryeval {

/**
 * Blueprint for nearest neighbor search iterator.
 *
 * The search iterator matches the K nearest neighbors in a multi-dimensional vector space,
 * where the query point and document points are dense tensors of order 1.
 */
class NearestNeighborBlueprint : public ComplexLeafBlueprint {
public:
    enum class Algorithm { EXACT, EXACT_FALLBACK, INDEX_TOP_K, INDEX_TOP_K_WITH_FILTER };
    struct HnswParams {
        uint32_t explore_additional_hits;
        double   distance_threshold;
        double   global_filter_lower_limit;
        double   global_filter_upper_limit;
        double   filter_first_upper_limit;
        double   filter_first_exploration;
        double   exploration_slack;
        bool     prefetch_tensors;
        double   target_hits_max_adjustment_factor;
    };

private:
    struct AnnStats {
        vespalib::duration                          time_allocated;
        vespalib::duration                          time_used;
        bool                                        terminated_early;
        bool                                        timeout_hit;
        search::tensor::NearestNeighborIndex::Stats index_stats;
        AnnStats();
        void flush(search::queryeval::QuerySetupStats& setup_stats) const;
        void visit(vespalib::ObjectVisitor& visitor) const;
    };

    std::unique_ptr<search::tensor::DistanceCalculator>         _distance_calc;
    const tensor::ITensorAttribute&                             _attr_tensor;
    const vespalib::eval::Value&                                _query_tensor;
    uint32_t                                                    _target_hits;
    uint32_t                                                    _adjusted_target_hits;
    bool                                                        _approximate;
    bool                                                        _quantize_query;
    const HnswParams                                            _hnsw_params;
    mutable NearestNeighborDistanceHeap                         _distance_heap;
    std::vector<search::tensor::NearestNeighborIndex::Neighbor> _found_hits;
    Algorithm                                                   _algorithm;
    std::shared_ptr<const GlobalFilter>                         _global_filter;
    bool                                                        _global_filter_set;
    std::optional<uint32_t>                                     _global_filter_hits;
    std::optional<double>                                       _global_filter_hit_ratio;
    std::shared_ptr<const GlobalFilter>                         _lazy_filter;
    std::optional<uint32_t>                                     _lazy_filter_hits;
    std::optional<double>                                       _lazy_filter_hit_ratio;
    bool                                                        _low_hit_ratio;
    bool                                                        _pending_index_search;
    MatchingPhase                                               _matching_phase;
    AnnStats                                                    _ann_stats;
    std::shared_ptr<QueryEvalStats>                             _eval_stats;

    static double convert_distance_threshold(double                                    distance_threshold,
                                             const search::tensor::DistanceCalculator& distance_calc);
    void perform_top_k(const search::tensor::NearestNeighborIndex* nns_index, const vespalib::Deadline& doom);

public:
    NearestNeighborBlueprint(const queryeval::FieldSpec&                         field,
                             std::unique_ptr<search::tensor::DistanceCalculator> distance_calc, uint32_t target_hits,
                             bool approximate, bool quantize_query, const HnswParams& hnsw_params);
    NearestNeighborBlueprint(const NearestNeighborBlueprint&) = delete;
    NearestNeighborBlueprint& operator=(const NearestNeighborBlueprint&) = delete;
    ~NearestNeighborBlueprint() override = default;
    const tensor::ITensorAttribute& get_attribute_tensor() const { return _attr_tensor; }
    const vespalib::eval::Value& get_query_tensor() const { return _query_tensor; }
    uint32_t get_target_hits() const { return _target_hits; }
    uint32_t get_adjusted_target_hits() const { return _adjusted_target_hits; }
    bool want_global_filter(GlobalFilterLimits& limits) const override;
    // Offers the GlobalFilter to the blueprint, which then decides whether to search the index or fall back to an
    // exact search. After calling this method, pending_index_search() has to be called to check if the blueprint
    // decided on an index search and perform_index_search() has to be called to perform the search.
    void set_global_filter(const GlobalFilter& global_filter, double estimated_hit_ratio) override;
    void set_lazy_filter(const GlobalFilter& lazy_filter) override;
    // Set the cost tier of this blueprint to State::COST_TIER_EXPENSIVE
    void set_cost_tier_to_expensive();
    // Whether the last call to want_global_filter() resulted in the decision to search the index.
    bool pending_index_search() const;
    // Perform the index search scheduled by the last call to set_global_filter().
    void perform_index_search(const vespalib::Deadline& doom, search::queryeval::QuerySetupStats& setup_stats);
    Algorithm get_algorithm() const { return _algorithm; }
    double get_distance_threshold() const { return _hnsw_params.distance_threshold; }
    const HnswParams& get_hnsw_params() const { return _hnsw_params; }
    [[nodiscard]] bool get_quantize_query() const noexcept { return _quantize_query; }

    double sort(InFlow in_flow) override;
    FlowStats calculate_flow_stats(uint32_t docid_limit) const override {
        return default_flow_stats(docid_limit, getState().estimate().estHits, 0);
    }

    std::unique_ptr<SearchIterator>
    createLeafSearch(const search::fef::TermFieldMatchDataArray& tfmda) const override;
    SearchIteratorUP createFilterSearchImpl(FilterConstraint constraint) const override {
        return create_default_filter(constraint);
    }
    // Install the given QueryEvalStats object in this blueprint.
    // The blueprint passes itt to the exact search iterators it creates,
    // and these write their stats to this object on their destruction.
    void install_stats(QueryEvalStats& stats);
    void visitMembers(vespalib::ObjectVisitor& visitor) const override;
    bool always_needs_unpack() const override;
    void set_matching_phase(MatchingPhase matching_phase) noexcept override;
    NearestNeighborBlueprint* asNearestNeighbor() noexcept final { return this; }
};

std::ostream& operator<<(std::ostream& out, NearestNeighborBlueprint::Algorithm algorithm);

} // namespace search::queryeval
