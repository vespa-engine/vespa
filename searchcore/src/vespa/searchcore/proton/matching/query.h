// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/searchlib/common/geo_location_spec.h>
#include <vespa/searchlib/common/serialized_query_tree.h>
#include <vespa/searchlib/fef/iindexenvironment.h>
#include <vespa/searchlib/fef/itermdata.h>
#include <vespa/searchlib/fef/matchdatalayout.h>
#include <vespa/searchlib/query/tree/node.h>
#include <vespa/searchlib/queryeval/blueprint.h>
#include <vespa/searchlib/queryeval/irequestcontext.h>
#include <vespa/searchlib/queryeval/posting_list_prefetch.h>

namespace vespalib {
struct ThreadBundle;
}
namespace search::engine {
class Trace;
}
namespace search::queryeval {
class QuerySetupStats;
}

namespace proton::matching {

class AnnDeadlineConfiguration;
class HandleRecorder;
class ViewResolver;
class ISearchContext;

class Query {
private:
    using Blueprint = search::queryeval::Blueprint;
    using GlobalFilter = search::queryeval::GlobalFilter;
    using ExecuteInfo = search::queryeval::ExecuteInfo;
    using IRequestContext = search::queryeval::IRequestContext;
    using GeoLocationSpec = search::common::GeoLocationSpec;
    using InFlow = search::queryeval::InFlow;
    using PostingListPrefetchParams = search::queryeval::PostingListPrefetchParams;
    search::query::Node::UP      _query_tree;
    InFlow                       _in_flow = InFlow(true);
    Blueprint::UP                _blueprint;
    Blueprint::UP                _whiteListBlueprint;
    std::vector<GeoLocationSpec> _locations;
    bool                         _needs_ranking = false;

public:
    /** Convenience typedef. */
    using GeoLocationSpecPtrs = std::vector<const GeoLocationSpec*>;

    /** How the blueprint tree was changed by handle_global_filter. */
    enum class GlobalFilterOutcome {
        UNCHANGED,        // the blueprint tree was not changed
        FILTER_SET,       // a global filter was set on the blueprint tree
        COST_TIER_CHANGED // no global filter was set, but cost tiers were changed
    };

    Query();
    ~Query();
    /**
     * Use the given blueprint as white list node in the blueprint
     * tree. The search iterator created by this blueprint should
     * return all visible / active documents as hits. These hits will
     * then be part of the result set for the query executed. Setting
     * this before building the query will enable additional
     * optimizations.
     *
     * @param whiteListBlueprint the blueprint used for white listing.
     **/
    void setWhiteListBlueprint(Blueprint::UP whiteListBlueprint);

    /**
     * Build query tree from a stack dump.
     *
     * @return success(true)/failure(false)
     **/
    bool buildTree(const search::SerializedQueryTree& queryTree, const std::string& location,
                   const ViewResolver& resolver, const search::fef::IIndexEnvironment& idxEnv);

    /**
     * Extract query terms from the query tree; to be used to build
     * the query environment.
     *
     * @param terms where to collect terms
     **/
    void extractTerms(std::vector<const search::fef::ITermData*>& terms);

    /**
     * Extract locations from the query tree; to be used to build
     * the query environment.
     *
     * @param locs where to collect locations
     **/
    void extractLocations(GeoLocationSpecPtrs& locs);

    /**
     * Reserve room for terms in the query in the given match data
     * layout. This function also prepares the createSearch function
     * for use.
     *
     * @param mdl match data layout
     **/
    void reserve_handles(search::fef::MatchDataLayout& mdl);

    void make_blueprint(const IRequestContext& requestContext, ISearchContext& context,
                        search::fef::MatchDataLayout& mdl);

    void tag_needed_handles(HandleRecorder& handle_recorder, const search::fef::IIndexEnvironment& index_env);

    /**
     * Optimize the query to be executed. This function should be
     * called after the reserveHandles function and before the
     * fetchPostings function. The only reason this is a separate
     * function is that the query optimization is so awesome that
     * testing becomes harder. Not calling this function enables the
     * test to verify the original query without optimization.
     **/
    void optimize(InFlow in_flow, bool sort_by_cost, bool keep_order);
    // Fetches the posting lists of the query. If prefetch is enabled, disk reads of memory mapped posting
    // lists are started for all terms, within the limits in the parameters.
    void fetchPostings(const ExecuteInfo& executeInfo, const PostingListPrefetchParams& prefetch_params = {});

    void handle_global_filter(const IRequestContext&          requestContext,
                              const AnnDeadlineConfiguration& ann_deadline_config, uint32_t docid_limit,
                              double global_filter_lower_limit, double global_filter_upper_limit,
                              search::queryeval::QuerySetupStats& setup_stats, search::engine::Trace& trace,
                              bool sort_by_cost, bool keep_order, bool use_lazy_filter = false);

    /**
     * Calculates and handles the global filter if needed by the blueprint tree.
     *
     * The estimated hit ratio from the blueprint tree is used to select strategy:
     * 1) estimated_hit_ratio < global_filter_lower_limit:
     *     No global filter is set. Nearest neighbor blueprints are moved to the expensive cost tier
     *     so that a white list blueprint can come before them.
     * 2) estimated_hit_ratio <= global_filter_upper_limit:
     *     Calculate the global filter and set it on the blueprint.
     * 3) estimated_hit_ratio > global_filter_upper_limit:
     *     Set a "match all filter" on the blueprint.
     *
     * @return how the blueprint was changed. If it was changed, it must be optimized and sorted again.
     */
    static GlobalFilterOutcome handle_global_filter(Blueprint& blueprint, const vespalib::Doom& doom,
                                                    const AnnDeadlineConfiguration& ann_deadline_config,
                                                    uint32_t docid_limit, double global_filter_lower_limit,
                                                    double                              global_filter_upper_limit,
                                                    vespalib::ThreadBundle&             thread_bundle,
                                                    search::queryeval::QuerySetupStats& setup_stats,
                                                    search::engine::Trace* trace, bool use_lazy_filter = false);

    static void perform_ann_searches(Blueprint& blueprint, const vespalib::Doom& doom,
                                     const AnnDeadlineConfiguration&     ann_deadline_config,
                                     search::queryeval::QuerySetupStats& setup_stats, search::engine::Trace* trace);

    void freeze();
    void set_matching_phase(search::queryeval::MatchingPhase matching_phase) const noexcept;

    /**
     * Create the actual search iterator tree used to find matches.
     *
     * @return iterator tree
     * @param md match data used for feature unpacking
     **/
    std::unique_ptr<search::queryeval::SearchIterator> createSearch(search::fef::MatchData& md) const;

    /**
     * Return an upper bound of how many hits this query will produce.
     * @return estimate of hits produced.
     */
    Blueprint::HitEstimate estimate() const;
    const Blueprint* peekRoot() const { return _blueprint.get(); }
    // Hand the QueryEvalStats object to the underlying blueprint tree
    void install_stats(search::queryeval::QueryEvalStats& stats);
    bool needs_ranking() const noexcept { return _needs_ranking; }
};

} // namespace proton::matching
