// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "query.h"

#include "ann_deadline_configuration.h"
#include "blueprintbuilder.h"
#include "matchdatareservevisitor.h"
#include "resolveviewvisitor.h"
#include "sameelementmodifier.h"
#include "tag_needed_handles.h"
#include "termdataextractor.h"
#include "unpacking_iterators_optimizer.h"

#include <vespa/document/datatype/positiondatatype.h>
#include <vespa/searchlib/common/geo_location_parser.h>
#include <vespa/searchlib/common/geo_location_spec.h>
#include <vespa/searchlib/engine/trace.h>
#include <vespa/searchlib/parsequery/stackdumpiterator.h>
#include <vespa/searchlib/query/proto_tree_converter.h>
#include <vespa/searchlib/query/tree/querytreecreator.h>
#include <vespa/searchlib/query/tree/templatetermvisitor.h>
#include <vespa/searchlib/queryeval/intermediate_blueprints.h>
#include <vespa/searchlib/queryeval/lazy_filter.h>
#include <vespa/searchlib/queryeval/nearest_neighbor_blueprint.h>
#include <vespa/searchlib/queryeval/queryeval_stats.h>
#include <vespa/vespalib/util/issue.h>
#include <vespa/vespalib/util/thread_bundle.h>

#include <queue>

#include <vespa/log/log.h>
LOG_SETUP(".proton.matching.query");

#include <vespa/searchlib/query/proto_tree_converter.hpp>

using document::PositionDataType;
using search::SerializedQueryTree;
using search::common::GeoLocation;
using search::common::GeoLocationParser;
using search::common::GeoLocationSpec;
using search::fef::IIndexEnvironment;
using search::fef::ITermData;
using search::fef::MatchData;
using search::fef::MatchDataLayout;
using search::query::LocationTerm;
using search::query::Node;
using search::query::QueryTreeCreator;
using search::query::TemplateTermVisitor;
using search::query::Weight;
using search::queryeval::AndBlueprint;
using search::queryeval::AndNotBlueprint;
using search::queryeval::Blueprint;
using search::queryeval::GlobalFilter;
using search::queryeval::IntermediateBlueprint;
using search::queryeval::IRequestContext;
using search::queryeval::MatchingPhase;
using search::queryeval::RankBlueprint;
using search::queryeval::SearchIterator;
using std::string;
using std::vector;
using vespalib::Issue;

namespace proton::matching {

namespace {

void trace_global_filter_decision(uint32_t trace_level, search::engine::Trace* trace, const std::string& decision,
                                  double estimated_hit_ratio, double lower_limit, double upper_limit) {
    if (trace && trace_level <= trace->getLevel()) {
        vespalib::slime::Cursor& cursor = trace->createCursor("global_filter_decision");
        cursor.setString("decision", decision);

        vespalib::slime::ObjectInserter inserter(cursor, "parameters");
        vespalib::slime::Cursor&        param_cursor = inserter.insertObject();
        param_cursor.setDouble("estimated_hit_ratio", estimated_hit_ratio);
        param_cursor.setDouble("lower_limit", lower_limit);
        param_cursor.setDouble("upper_limit", upper_limit);
    }
}

Node::UP inject(Node::UP query, Node::UP to_inject) {
    if (auto* my_and = dynamic_cast<search::query::And*>(query.get())) {
        my_and->append(std::move(to_inject));
    } else if (dynamic_cast<search::query::Rank*>(query.get()) ||
               dynamic_cast<search::query::LabelWrapper*>(query.get()) ||
               dynamic_cast<search::query::AndNot*>(query.get()))
    {
        auto& root = static_cast<search::query::Intermediate&>(*query);
        root.prepend(inject(root.stealFirst(), std::move(to_inject)));
    } else {
        auto new_root = std::make_unique<ProtonAnd>();
        new_root->append(std::move(query));
        new_root->append(std::move(to_inject));
        query = std::move(new_root);
    }
    return query;
}

void find_location_terms(Node* node, std::vector<LocationTerm*>& locations) {
    if (node->isLocationTerm()) {
        locations.push_back(static_cast<LocationTerm*>(node));
    } else if (node->isIntermediate()) {
        auto parent = static_cast<const search::query::Intermediate*>(node);
        for (Node* child : parent->getChildren()) {
            find_location_terms(child, locations);
        }
    }
}

std::vector<LocationTerm*> find_location_terms(Node* tree) {
    std::vector<LocationTerm*> locations;
    find_location_terms(tree, locations);
    return locations;
}

GeoLocationSpec parse_location_string(const string& str) {
    GeoLocationSpec empty;
    if (str.empty()) {
        return empty;
    }
    GeoLocationParser parser;
    if (parser.parseWithField(str)) {
        auto attr_name = PositionDataType::getZCurveFieldName(parser.getFieldName());
        return GeoLocationSpec{attr_name, parser.getGeoLocation()};
    } else {
        Issue::report("Location parse error (location: '%s'): %s", str.c_str(), parser.getParseError());
    }
    return empty;
}

GeoLocationSpec process_location_term(LocationTerm& pterm) {
    auto old_view = pterm.getView();
    auto new_view = PositionDataType::getZCurveFieldName(old_view);
    pterm.setView(new_view);
    const GeoLocation& loc = pterm.getTerm();
    return GeoLocationSpec{new_view, loc};
}

void exchange_location_nodes(const string& location_str, Node::UP& query_tree,
                             std::vector<GeoLocationSpec>& fef_locations) __attribute__((noinline));

void exchange_location_nodes(const string& location_str, Node::UP& query_tree,
                             std::vector<GeoLocationSpec>& fef_locations) {
    std::vector<GeoLocationSpec> locationSpecs;

    auto parsed = parse_location_string(location_str);
    if (parsed.location.valid()) {
        locationSpecs.push_back(parsed);
    }
    for (LocationTerm* pterm : find_location_terms(query_tree.get())) {
        auto spec = process_location_term(*pterm);
        if (spec.location.valid()) {
            locationSpecs.push_back(spec);
        }
    }
    for (const GeoLocationSpec& spec : locationSpecs) {
        if (spec.location.has_point) {
            fef_locations.push_back(spec);
        }
    }
    if (parsed.location.can_limit()) {
        int32_t id = -1;
        Weight  weight(100);
        query_tree = inject(std::move(query_tree),
                            std::make_unique<ProtonLocationTerm>(parsed.location, parsed.field_name, id, weight));
    }
}

/*
 * WeakAnd, WandTerm, NearestNeighborTerm and SparseTensorWandTerm query operators need ranking since
 * doUnpack is used to update threshold during query evaluation.
 */
class NeedsRankingVisitor : public TemplateTermVisitor<NeedsRankingVisitor, ProtonNodeTypes> {
    bool _needs_ranking;

public:
    NeedsRankingVisitor();
    ~NeedsRankingVisitor() override;
    template <class TermNode> void visitTerm(TermNode&) {}
    void visit(ProtonNodeTypes::WeakAnd&) override { _needs_ranking = true; }
    void visitTerm(ProtonNodeTypes::WandTerm&) { _needs_ranking = true; }
    void visitTerm(ProtonNodeTypes::NearestNeighborTerm&) { _needs_ranking = true; }
    void visitTerm(ProtonNodeTypes::SparseTensorWandTerm&) { _needs_ranking = true; }
    bool needs_ranking() const noexcept { return _needs_ranking; }
};

NeedsRankingVisitor::NeedsRankingVisitor()
    : TemplateTermVisitor<NeedsRankingVisitor, ProtonNodeTypes>(), _needs_ranking(false) {
}

NeedsRankingVisitor::~NeedsRankingVisitor() = default;

Node::UP create_query_tree(const SerializedQueryTree& queryTree) {
    QueryTreeCreator<ProtonNodeTypes> converter;
    return queryTree.apply(converter);
}

} // namespace

Query::Query() = default;
Query::~Query() = default;

bool Query::buildTree(const SerializedQueryTree& queryTree, const string& location, const ViewResolver& resolver,
                      const IIndexEnvironment& indexEnv) {
    _query_tree = create_query_tree(queryTree);
    if (_query_tree) {
        SameElementModifier prefixSameElementSubIndexes;
        _query_tree->accept(prefixSameElementSubIndexes);
        exchange_location_nodes(location, _query_tree, _locations);
        _query_tree = UnpackingIteratorsOptimizer::optimize(std::move(_query_tree), bool(_whiteListBlueprint));
        ResolveViewVisitor resolve_visitor(resolver, indexEnv);
        _query_tree->accept(resolve_visitor);
        NeedsRankingVisitor need_ranking_visitor;
        _query_tree->accept(need_ranking_visitor);
        _needs_ranking = need_ranking_visitor.needs_ranking();
        return true;
    } else {
        Issue::report("invalid query");
        return false;
    }
}

void Query::extractTerms(vector<const ITermData*>& terms) {
    TermDataExtractor::extractTerms(*_query_tree, terms);
}

void Query::extractLocations(vector<const GeoLocationSpec*>& locations) {
    locations.clear();
    for (const auto& loc : _locations) {
        locations.push_back(&loc);
    }
}

void Query::setWhiteListBlueprint(Blueprint::UP whiteListBlueprint) {
    _whiteListBlueprint = std::move(whiteListBlueprint);
}

void Query::reserve_handles(MatchDataLayout& mdl) {
    MatchDataReserveVisitor reserve_visitor(mdl);
    _query_tree->accept(reserve_visitor);
}

void Query::make_blueprint(const IRequestContext& requestContext, ISearchContext& context, MatchDataLayout& mdl) {
    _blueprint = BlueprintBuilder::build(requestContext, *_query_tree, std::move(_whiteListBlueprint), context, mdl);
    LOG(debug, "original blueprint:\n%s\n", _blueprint->asString().c_str());
}

void Query::tag_needed_handles(HandleRecorder& handle_recorder, const search::fef::IIndexEnvironment& index_env) {
    proton::matching::tag_needed_handles(*_query_tree, handle_recorder, index_env);
}

void Query::optimize(InFlow in_flow, bool sort_by_cost, bool keep_order) {
    _in_flow = in_flow;
    bool allow_force_strict = sort_by_cost && in_flow.strict();
    auto opts =
        Blueprint::Options().sort_by_cost(sort_by_cost).allow_force_strict(allow_force_strict).keep_order(keep_order);
    _blueprint = Blueprint::optimize_and_sort(std::move(_blueprint), in_flow, opts);
    LOG(debug, "optimized blueprint:\n%s\n", _blueprint->asString().c_str());
}

void Query::fetchPostings(const ExecuteInfo& executeInfo, const PostingListPrefetchParams& prefetch_params) {
    if (!prefetch_params.enabled) {
        _blueprint->fetchPostings(executeInfo);
        return;
    }
    // Collect the memory mapped posting lists and bitvectors to prefetch, then let the kernel read them
    // concurrently.
    search::queryeval::PostingListPrefetch prefetch(prefetch_params);
    _blueprint->fetchPostings(ExecuteInfo::create(executeInfo, &prefetch));
    prefetch.advise();
}

void Query::handle_global_filter(const IRequestContext&          requestContext,
                                 const AnnDeadlineConfiguration& ann_deadline_config, uint32_t docid_limit,
                                 double global_filter_lower_limit, double global_filter_upper_limit,
                                 search::queryeval::QuerySetupStats& setup_stats, search::engine::Trace& trace,
                                 bool sort_by_cost, bool keep_order, bool use_lazy_filter) {
    auto outcome = handle_global_filter(*_blueprint, requestContext.getDoom(), ann_deadline_config, docid_limit,
                                        global_filter_lower_limit, global_filter_upper_limit,
                                        requestContext.thread_bundle(), setup_stats, &trace, use_lazy_filter);
    if (outcome == GlobalFilterOutcome::UNCHANGED) {
        return;
    }
    // optimized order may change after accounting for global filter or changed cost tiers:
    trace.addEvent(5, (outcome == GlobalFilterOutcome::FILTER_SET)
                          ? "Optimize query execution plan to account for global filter"
                          : "Optimize query execution plan to account for changed cost tiers");
    auto opts =
        Blueprint::Options().sort_by_cost(sort_by_cost).allow_force_strict(sort_by_cost).keep_order(keep_order);
    _blueprint = Blueprint::optimize_and_sort(std::move(_blueprint), _in_flow, opts);
    LOG(debug, "blueprint after handle_global_filter:\n%s\n", _blueprint->asString().c_str());
    // strictness may change if optimized order changed:
    // (posting lists were fetched, and prefetched if enabled, before the global filter was handled)
    search::queryeval::FetchPostingsProfilerGuard guard(*_blueprint);
    fetchPostings(ExecuteInfo::create(_in_flow.rate(), requestContext.getDoom(), requestContext.thread_bundle()));
}

Query::GlobalFilterOutcome Query::handle_global_filter(Blueprint& blueprint, const vespalib::Doom& doom,
                                                       const AnnDeadlineConfiguration& ann_deadline_config,
                                                       uint32_t docid_limit, double global_filter_lower_limit,
                                                       double                              global_filter_upper_limit,
                                                       vespalib::ThreadBundle&             thread_bundle,
                                                       search::queryeval::QuerySetupStats& setup_stats,
                                                       search::engine::Trace* trace, bool use_lazy_filter) {
    using search::queryeval::Blueprint;
    using search::queryeval::GlobalFilter;
    double estimated_hit_ratio = blueprint.getState().hit_ratio(docid_limit);

    // Check if blueprint wants global filter and get any limit overrides
    Blueprint::GlobalFilterLimits limits;
    if (!blueprint.want_global_filter(limits)) {
        return GlobalFilterOutcome::UNCHANGED;
    }

    // Use overrides from blueprint if provided
    double effective_lower_limit = limits.lower_limit.value_or(global_filter_lower_limit);
    double effective_upper_limit = limits.upper_limit.value_or(global_filter_upper_limit);

    if (estimated_hit_ratio < effective_lower_limit) {
        if (trace && trace->shouldTrace(5)) {
            trace->addEvent(5, "Skip calculate global filter");
        }
        trace_global_filter_decision(5, trace, "Skip", estimated_hit_ratio, effective_lower_limit,
                                     effective_upper_limit);

        // We are skipping the global filter computation on the premise that this query matches only very few
        // documents, i.e., the estimated hit ratio is very low, and using exact nearest neighbor search to compute
        // the distances to these documents is cheap.
        // A WhiteListBlueprint that only matches very few documents can be the reason for the low estimated
        // hit ratio. Hence, we have to make sure that the WhiteListBlueprint comes before the
        // NearestNeighborBlueprints to reap the benefits of the low estimated hit ratio. The WhiteListBlueprint is in
        // the expensive cost tier, however, which means that we have to mark the NearestNeighborBlueprints also as
        // expensive to allow them to come after the WhiteListBlueprint.
        // The blueprint tree has already been sorted at this point, so the caller must sort it again for the changed
        // cost tiers to take effect.
        bool changed_cost_tier = false;
        blueprint.each_node_post_order([&changed_cost_tier](Blueprint& bp) {
            if (auto nearest_neighbor = bp.asNearestNeighbor()) {
                nearest_neighbor->set_cost_tier_to_expensive();
                changed_cost_tier = true;
            }
        });

        return changed_cost_tier ? GlobalFilterOutcome::COST_TIER_CHANGED : GlobalFilterOutcome::UNCHANGED;
    }

    std::shared_ptr<search::queryeval::GlobalFilter> lazy_filter;
    if (use_lazy_filter) {
        if (trace && trace->shouldTrace(5)) {
            trace->addEvent(5, "Calculate lazy filter");
        }
        lazy_filter = blueprint.create_lazy_filter();
    }

    std::shared_ptr<GlobalFilter> global_filter;
    if (estimated_hit_ratio <= effective_upper_limit) {
        if (trace && trace->shouldTrace(5)) {
            trace->addEvent(5, "Calculate global filter");
        }
        trace_global_filter_decision(5, trace, "Calculate", estimated_hit_ratio, effective_lower_limit,
                                     effective_upper_limit);
        global_filter = GlobalFilter::create(blueprint, docid_limit, thread_bundle, trace);
        if (!global_filter->is_active()) {
            estimated_hit_ratio = 1.0;
            if (trace && trace->shouldTrace(5)) {
                trace->addEvent(5, "Global filter matches everything");
            }
        }
    } else {
        if (trace && trace->shouldTrace(5)) {
            trace->addEvent(5, "Create match everything global filter");
        }
        trace_global_filter_decision(5, trace, "Match everything", estimated_hit_ratio, effective_lower_limit,
                                     effective_upper_limit);
        global_filter = GlobalFilter::create();
    }
    if (use_lazy_filter) {
        if (lazy_filter->is_active()) {
            if (trace && trace->shouldTrace(5)) {
                trace->addEvent(5, "Apply active lazy filter");
            }
            blueprint.set_lazy_filter(*lazy_filter);
        }
    }
    if (trace) {
        trace->addEvent(5, "Handle global filter in query execution plan");
    }
    blueprint.set_global_filter(*global_filter, estimated_hit_ratio);
    perform_ann_searches(blueprint, doom, ann_deadline_config, setup_stats, trace);
    return GlobalFilterOutcome::FILTER_SET;
}

void Query::perform_ann_searches(Blueprint& blueprint, const vespalib::Doom& doom,
                                 const AnnDeadlineConfiguration&     ann_deadline_config,
                                 search::queryeval::QuerySetupStats& setup_stats, search::engine::Trace* trace) {
    std::queue<search::queryeval::NearestNeighborBlueprint*> ann_blueprints;
    blueprint.each_node_post_order([&ann_blueprints](Blueprint& bp) {
        if (auto nearest_neighbor = bp.asNearestNeighbor()) {
            if (nearest_neighbor->pending_index_search()) {
                ann_blueprints.push(nearest_neighbor);
            }
        }
    });
    if (trace && !ann_blueprints.empty()) {
        trace->addEvent(5, "Perform ANN search(es)");
    }
    while (!ann_blueprints.empty()) {
        const vespalib::Deadline deadline = ann_deadline_config.make_ann_deadline(doom, ann_blueprints.size());
        ann_blueprints.front()->perform_index_search(deadline, setup_stats);
        ann_blueprints.pop();
    }
}

void Query::freeze() {
    _blueprint->freeze();
}

void Query::set_matching_phase(MatchingPhase matching_phase) const noexcept {
    _blueprint->set_matching_phase(matching_phase);
}

Blueprint::HitEstimate Query::estimate() const {
    return _blueprint->getState().estimate();
}

SearchIterator::UP Query::createSearch(MatchData& md) const {
    return _blueprint->createSearch(md);
}

void Query::install_stats(search::queryeval::QueryEvalStats& stats) {
    _blueprint->each_node_post_order([&stats](Blueprint& blueprint) {
        auto nearest_neighbor = blueprint.asNearestNeighbor();
        if (nearest_neighbor) {
            nearest_neighbor->install_stats(stats);
        }
    });
}

} // namespace proton::matching
