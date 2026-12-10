// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "attribute_blueprint_factory.h"

#include "attribute_object_visitor.h"
#include "attribute_weighted_set_blueprint.h"
#include "direct_multi_term_blueprint.h"
#include "direct_posting_store_flow_stats_adapter.h"
#include "i_docid_posting_store.h"
#include "i_docid_with_weight_posting_store.h"
#include "in_term_search.h"
#include "multi_term_or_filter_search.h"
#include "predicate_attribute.h"

#include <vespa/check_require.h>
#include <vespa/searchcommon/attribute/config.h>
#include <vespa/searchcommon/attribute/hit_estimate_flow_stats_adapter.h>
#include <vespa/searchlib/common/location.h>
#include <vespa/searchlib/common/locationiterators.h>
#include <vespa/searchlib/query/query_term_decoder.h>
#include <vespa/searchlib/query/query_term_ucs4.h>
#include <vespa/searchlib/query/streaming/queryterm.h>
#include <vespa/searchlib/query/tree/stackdumpcreator.h>
#include <vespa/searchlib/queryeval/andsearchstrict.h>
#include <vespa/searchlib/queryeval/create_blueprint_params.h>
#include <vespa/searchlib/queryeval/create_blueprint_visitor_helper.h>
#include <vespa/searchlib/queryeval/dot_product_blueprint.h>
#include <vespa/searchlib/queryeval/dot_product_search.h>
#include <vespa/searchlib/queryeval/emptysearch.h>
#include <vespa/searchlib/queryeval/filter_wrapper.h>
#include <vespa/searchlib/queryeval/flow_tuning.h>
#include <vespa/searchlib/queryeval/get_weight_from_node.h>
#include <vespa/searchlib/queryeval/intermediate_blueprints.h>
#include <vespa/searchlib/queryeval/irequestcontext.h>
#include <vespa/searchlib/queryeval/lazy_filter.h>
#include <vespa/searchlib/queryeval/leaf_blueprints.h>
#include <vespa/searchlib/queryeval/nearest_neighbor_blueprint.h>
#include <vespa/searchlib/queryeval/orlikesearch.h>
#include <vespa/searchlib/queryeval/predicate_blueprint.h>
#include <vespa/searchlib/queryeval/sparse_tensor_dot_product_blueprint.h>
#include <vespa/searchlib/queryeval/sparse_tensor_wand_blueprint.h>
#include <vespa/searchlib/queryeval/wand/parallel_weak_and_blueprint.h>
#include <vespa/searchlib/queryeval/wand/parallel_weak_and_search.h>
#include <vespa/searchlib/queryeval/weighted_set_term_blueprint.h>
#include <vespa/searchlib/queryeval/weighted_set_term_search.h>
#include <vespa/searchlib/tensor/dense_tensor_attribute.h>
#include <vespa/vespalib/util/exceptions.h>
#include <vespa/vespalib/util/issue.h>
#include <vespa/vespalib/util/regexp.h>
#include <vespa/vespalib/util/require.h>

#include <vespa/searchlib/queryeval/field_spec.hpp>

#include <charconv>
#include <limits>

#include <vespa/log/log.h>
LOG_SETUP(".searchlib.attribute.attribute_blueprint_factory");

using search::attribute::BasicType;
using search::attribute::CollectionType;
using search::attribute::Config;
using search::attribute::IAttributeVector;
using search::attribute::ISearchContext;
using search::attribute::SearchContextParams;
using search::fef::TermFieldMatchData;
using search::fef::TermFieldMatchDataArray;
using search::fef::TermFieldMatchDataPosition;
using search::query::Location;
using search::query::LocationTerm;
using search::query::MultiTerm;
using search::query::Node;
using search::query::NumberTerm;
using search::query::PredicateQuery;
using search::query::PrefixTerm;
using search::query::RangeTerm;
using search::query::RegExpTerm;
using search::query::StackDumpCreator;
using search::query::StringRangeTerm;
using search::query::StringTerm;
using search::query::SubstringTerm;
using search::query::SuffixTerm;
using search::query::Term;
using search::queryeval::AndBlueprint;
using search::queryeval::AndSearchStrict;
using search::queryeval::Blueprint;
using search::queryeval::ComplexLeafBlueprint;
using search::queryeval::CreateBlueprintParams;
using search::queryeval::CreateBlueprintVisitorHelper;
using search::queryeval::DotProductBlueprint;
using search::queryeval::FieldSpec;
using search::queryeval::FieldSpecBase;
using search::queryeval::FieldSpecBaseList;
using search::queryeval::FilterWrapper;
using search::queryeval::IRequestContext;
using search::queryeval::MatchingPhase;
using search::queryeval::NoUnpack;
using search::queryeval::OrLikeSearch;
using search::queryeval::OrSearch;
using search::queryeval::ParallelWeakAndBlueprint;
using search::queryeval::PredicateBlueprint;
using search::queryeval::Searchable;
using search::queryeval::SearchIterator;
using search::queryeval::SimpleLeafBlueprint;
using search::queryeval::StrictHeapOrSearch;
using search::queryeval::WeightedSetTermBlueprint;
using search::queryeval::flow::btree_cost;
using search::queryeval::flow::btree_strict_cost;
using search::queryeval::flow::estimate_when_unknown;
using search::queryeval::flow::get_num_indirections;
using search::queryeval::flow::lookup_cost;
using search::queryeval::flow::lookup_strict_cost;
using search::tensor::DenseTensorAttribute;
using search::tensor::ITensorAttribute;
using std::string;
using vespalib::Issue;
using vespalib::geo::ZCurve;

namespace search {
namespace {

class NodeAsKey final : public IDirectPostingStore::LookupKey {
public:
    NodeAsKey(const Node& node, std::string& scratchPad) : _node(node), _scratchPad(scratchPad) {}

    std::string_view asString() const override { return queryeval::termAsString(_node, _scratchPad); }

private:
    const Node&  _node;
    std::string& _scratchPad;
};
//-----------------------------------------------------------------------------

/**
 * Blueprint for creating regular, stack-based attribute iterators.
 **/
class AttributeFieldBlueprint : public SimpleLeafBlueprint {
private:
    const IAttributeVector& _attr;
    // Must take a copy of the query term for visitMembers()
    // as only a few ISearchContext implementations exposes the query term.
    std::string            _query_term;
    ISearchContext::UP     _search_context;
    attribute::HitEstimate _hit_estimate;
    enum Type { INT, FLOAT, OTHER };
    Type _type;

public:
    AttributeFieldBlueprint(FieldSpecBase field, const IAttributeVector& attribute, const string& query_stack,
                            const SearchContextParams& params);
    AttributeFieldBlueprint(FieldSpecBase field, const IAttributeVector& attribute, QueryTermSimple::UP term,
                            const SearchContextParams& params);
    ~AttributeFieldBlueprint() override;

    search::queryeval::FlowStats calculate_flow_stats(uint32_t docid_limit) const override {
        if (_hit_estimate.is_unknown()) {
            // E.g. attributes without fast-search are not able to provide a hit estimate.
            // In addition, matching is lookup based, and we are not able to skip documents efficiently when being
            // strict.
            size_t indirections = get_num_indirections(_attr.getBasicType(), _attr.getCollectionType());
            return {estimate_when_unknown(), lookup_cost(indirections), lookup_strict_cost(indirections)};
        } else {
            double rel_est = abs_to_rel_est(_hit_estimate.est_hits(), docid_limit);
            double merge_factor = _search_context->posting_list_merge_factor();
            return {rel_est, btree_cost(rel_est), btree_strict_cost(rel_est, merge_factor)};
        }
    }

    SearchIteratorUP createLeafSearch(const TermFieldMatchDataArray& tfmda) const override {
        CHECK(tfmda.size() == 1);
        return _search_context->createIterator(tfmda[0], strict());
    }

    SearchIterator::UP createSearchImpl(fef::MatchData& md) const override {
        const State& state = getState();
        CHECK(state.numFields() == 1);
        return _search_context->createIterator(state.field(0).resolve(md), strict());
    }

    SearchIteratorUP createFilterSearchImpl(FilterConstraint constraint) const override {
        (void)constraint; // We provide an iterator with exact results, so no need to take constraint into
                          // consideration.
        auto wrapper = std::make_unique<FilterWrapper>(getState().numFields());
        wrapper->wrap(createLeafSearch(wrapper->tfmda()));
        return wrapper;
    }

    void fetchPostings(const queryeval::ExecuteInfo& execInfo) override {
        _search_context->fetchPostings(execInfo, strict());
    }

    void visitMembers(vespalib::ObjectVisitor& visitor) const override;

    const attribute::ISearchContext* get_attribute_search_context() const noexcept final {
        return _search_context.get();
    }
    bool getRange(search::NumericRangeSpec& range_spec) const override;
};

AttributeFieldBlueprint::~AttributeFieldBlueprint() = default;

AttributeFieldBlueprint::AttributeFieldBlueprint(FieldSpecBase field, const IAttributeVector& attribute,
                                                 const string& query_stack, const SearchContextParams& params)
    : AttributeFieldBlueprint(field, attribute, QueryTermDecoder::decodeTerm(query_stack), params) {
}

AttributeFieldBlueprint::AttributeFieldBlueprint(FieldSpecBase field, const IAttributeVector& attribute,
                                                 QueryTermSimple::UP term, const SearchContextParams& params)
    : SimpleLeafBlueprint(field),
      _attr(attribute),
      _query_term(term->getTermString()),
      _search_context(attribute.createSearchContext(std::move(term), params)),
      _hit_estimate(_search_context->calc_hit_estimate()),
      _type(OTHER) {
    uint32_t    estHits = _hit_estimate.est_hits();
    HitEstimate estimate(estHits, estHits == 0);
    setEstimate(estimate);
    if (attribute.isFloatingPointType()) {
        _type = FLOAT;
    } else if (attribute.isIntegerType()) {
        _type = INT;
    }
}

void AttributeFieldBlueprint::visitMembers(vespalib::ObjectVisitor& visitor) const {
    LeafBlueprint::visitMembers(visitor);
    visit_attribute(visitor, _attr);
    visit(visitor, "query_term", _query_term);
}

//-----------------------------------------------------------------------------

template <bool is_strict, typename Parent> struct LocationPreFilterIterator : public Parent {
    explicit LocationPreFilterIterator(OrSearch::Children children) : Parent(std::move(children), NoUnpack()) {}
    void doUnpack(uint32_t) override {}
};

class LocationPreFilterBlueprint : public ComplexLeafBlueprint {
private:
    using AttrHitEstimate = attribute::HitEstimate;
    const IAttributeVector&         _attribute;
    std::vector<ISearchContext::UP> _rangeSearches;
    std::vector<AttrHitEstimate>    _estimates;
    bool                            _should_use;

public:
    LocationPreFilterBlueprint(const FieldSpec& field, const IAttributeVector& attribute,
                               const ZCurve::RangeVector& rangeVector, const SearchContextParams& scParams)
        : ComplexLeafBlueprint(field), _attribute(attribute), _rangeSearches(), _estimates(), _should_use(false) {
        uint64_t                estHits(0);
        const IAttributeVector& attr(_attribute);
        for (const ZCurve::Range& r : rangeVector) {
            auto range_spec = std::make_unique<NumericRangeSpec>();
            range_spec->valid = true;
            range_spec->valid_integers = true;
            range_spec->int64_lower_limit = r.min();
            range_spec->int64_upper_limit = r.max();
            auto term =
                std::make_unique<streaming::QueryTerm>(QueryTermSimple::Type::WORD, "", std::move(range_spec));
            _rangeSearches.push_back(attr.createSearchContext(std::move(term), scParams));
            _estimates.push_back(_rangeSearches.back()->calc_hit_estimate());
            estHits += _estimates.back().est_hits();
            LOG(debug, "Range [%" PRId64 ",%" PRId64 "] estHits %" PRId64, r.min(), r.max(), estHits);
        }
        if (estHits > attr.getNumDocs()) {
            estHits = attr.getNumDocs();
        }
        if (estHits * 10 < attr.getNumDocs()) {
            _should_use = true;
        }
        HitEstimate estimate(estHits, estHits == 0);
        setEstimate(estimate);
        set_allow_termwise_eval(true);
    }

    ~LocationPreFilterBlueprint() override;

    bool should_use() const { return _should_use; }

    double sort(queryeval::InFlow in_flow) override {
        resolve_strict(in_flow);
        return abs_cost();
    }
    queryeval::FlowStats calculate_flow_stats(uint32_t docid_limit) const override {
        using OrFlow = search::queryeval::OrFlow;
        using MyAdapter = attribute::HitEstimateFlowStatsAdapter;
        size_t indirections =
            queryeval::flow::get_num_indirections(_attribute.getBasicType(), _attribute.getCollectionType());
        double est = OrFlow::estimate_of(MyAdapter(docid_limit, indirections), _estimates);
        return {est, OrFlow::cost_of(MyAdapter(docid_limit, indirections), _estimates, false),
                OrFlow::cost_of(MyAdapter(docid_limit, indirections), _estimates, true) +
                    queryeval::flow::heap_cost(est, _estimates.size())};
    }

    SearchIterator::UP createLeafSearch(const TermFieldMatchDataArray& tfmda) const override {
        OrSearch::Children children;
        for (auto& search : _rangeSearches) {
            children.push_back(search->createIterator(tfmda[0], strict()));
        }
        if (strict()) {
            if (children.size() < 0x70) {
                using Parent = StrictHeapOrSearch<NoUnpack, vespalib::LeftArrayHeap, uint8_t>;
                return std::make_unique<LocationPreFilterIterator<true, Parent>>(std::move(children));
            } else {
                using Parent = StrictHeapOrSearch<NoUnpack, vespalib::LeftHeap, uint32_t>;
                return std::make_unique<LocationPreFilterIterator<true, Parent>>(std::move(children));
            }
        } else {
            using Parent = OrLikeSearch<false, NoUnpack>;
            return std::make_unique<LocationPreFilterIterator<false, Parent>>(std::move(children));
        }
    }
    SearchIteratorUP createFilterSearchImpl(FilterConstraint constraint) const override {
        if (constraint == FilterConstraint::UPPER_BOUND) {
            auto wrapper = std::make_unique<FilterWrapper>(getState().numFields());
            wrapper->wrap(createLeafSearch(wrapper->tfmda()));
            return wrapper;

        } else {
            REQUIRE_EQ(constraint, FilterConstraint::LOWER_BOUND);
            return std::make_unique<queryeval::EmptySearch>();
        }
    }

    void fetchPostings(const queryeval::ExecuteInfo& execInfo) override {
        for (auto& search : _rangeSearches) {
            search->fetchPostings(execInfo, strict());
        }
    }

    void visitMembers(vespalib::ObjectVisitor& visitor) const override {
        LeafBlueprint::visitMembers(visitor);
        visit_attribute(visitor, _attribute);
    }
};

LocationPreFilterBlueprint::~LocationPreFilterBlueprint() = default;

//-----------------------------------------------------------------------------

class LocationPostFilterBlueprint : public ComplexLeafBlueprint {
private:
    const IAttributeVector& _attribute;
    common::Location        _location;
    HitEstimate             _pre_filter_estimate;

public:
    LocationPostFilterBlueprint(const FieldSpec& field, const IAttributeVector& attribute, const Location& loc)
        : ComplexLeafBlueprint(field), _attribute(attribute), _location(loc), _pre_filter_estimate() {
        uint32_t estHits = 0;
        if (loc.valid()) {
            _location.setVec(attribute);
            estHits = _attribute.getNumDocs();
        }
        LOG(debug, "location %s in attribute with numdocs %u", loc.getOldFormatString().c_str(), estHits);
        HitEstimate estimate(estHits, estHits == 0);
        setEstimate(estimate);
    }

    ~LocationPostFilterBlueprint() override;

    const common::Location& location() const { return _location; }

    void set_pre_filter_estimate(const HitEstimate& estimate) { _pre_filter_estimate = estimate; }

    double sort(queryeval::InFlow in_flow) override {
        resolve_strict(in_flow);
        return abs_cost();
    }

    queryeval::FlowStats calculate_flow_stats(uint32_t) const override { return default_flow_stats(0); }

    SearchIterator::UP createLeafSearch(const TermFieldMatchDataArray& tfmda) const override {
        if (tfmda.size() == 1) {
            // search in exactly one field
            fef::TermFieldMatchData& tfmd = *tfmda[0];
            return common::create_location_iterator(tfmd, _attribute.getNumDocs(), strict(), _location);
        } else {
            LOG(debug, "wrong size tfmda: %zu (fallback to old location iterator)\n", tfmda.size());
        }
        return FastS_AllocLocationIterator(_attribute.getNumDocs(), strict(), _location);
    }
    SearchIteratorUP createFilterSearchImpl(FilterConstraint constraint) const override {
        return create_default_filter(constraint);
    }
    std::shared_ptr<queryeval::GlobalFilter> create_lazy_filter() const override {
        return queryeval::LocationLazyFilter::create(_location, _pre_filter_estimate);
    }
    void visitMembers(vespalib::ObjectVisitor& visitor) const override {
        LeafBlueprint::visitMembers(visitor);
        visit_attribute(visitor, _attribute);
    }
};

//-----------------------------------------------------------------------------

Blueprint::UP make_location_blueprint(const FieldSpec& field, const IAttributeVector& attribute, const Location& loc,
                                      const SearchContextParams& scParams) {
    LOG(debug, "make_location_blueprint(fieldId[%u], p[%d,%d], r[%u], aspect[%u], bb[[%d,%d],[%d,%d]])",
        field.getFieldId(), loc.point.x, loc.point.y, loc.radius, loc.x_aspect.multiplier, loc.bounding_box.x.low,
        loc.bounding_box.x.high, loc.bounding_box.y.low, loc.bounding_box.y.high);
    auto                    post_filter = std::make_unique<LocationPostFilterBlueprint>(field, attribute, loc);
    const common::Location& location = post_filter->location();
    if (location.bounding_box.x.low > location.bounding_box.x.high ||
        location.bounding_box.y.low > location.bounding_box.y.high)
    {
        return std::make_unique<queryeval::EmptyBlueprint>(field);
    }
    ZCurve::RangeVector rangeVector = ZCurve::find_ranges(location.bounding_box.x.low, location.bounding_box.y.low,
                                                          location.bounding_box.x.high, location.bounding_box.y.high);
    auto pre_filter = std::make_unique<LocationPreFilterBlueprint>(field, attribute, rangeVector, scParams);
    post_filter->set_pre_filter_estimate(pre_filter->getState().estimate());
    if (!pre_filter->should_use()) {
        LOG(debug, "only use post filter");
        return post_filter;
    }
    auto root = std::make_unique<AndBlueprint>();
    root->addChild(std::move(pre_filter));
    root->addChild(std::move(post_filter));
    return root;
}

LocationPostFilterBlueprint::~LocationPostFilterBlueprint() = default;

class LookupKey : public IDirectPostingStore::LookupKey {
public:
    LookupKey(MultiTerm& terms, uint32_t index) : _terms(terms), _index(index) {}

    std::string_view asString() const override { return _terms.getAsString(_index).first; }

    bool asInteger(int64_t& value) const override {
        value = _terms.getAsInteger(_index).first;
        return true;
    }

private:
    const MultiTerm& _terms;
    uint32_t         _index;
};

//-----------------------------------------------------------------------------

class DirectWandBlueprint : public queryeval::ComplexLeafBlueprint {
private:
    using WeakAndPriorityQueue = queryeval::WeakAndPriorityQueue;
    std::unique_ptr<WeakAndPriorityQueue>          _scores;
    const queryeval::wand::score_t                 _scoreThreshold;
    double                                         _thresholdBoostFactor;
    const uint32_t                                 _scoresAdjustFrequency;
    std::vector<int32_t>                           _weights;
    std::vector<IDirectPostingStore::LookupResult> _terms;
    const IDocidWithWeightPostingStore&            _attr;
    vespalib::datastore::EntryRef                  _dictionary_snapshot;
    MatchingPhase                                  _matching_phase;

public:
    DirectWandBlueprint(const FieldSpec& field, const IDocidWithWeightPostingStore& attr, uint32_t scoresToTrack,
                        queryeval::wand::score_t scoreThreshold, double thresholdBoostFactor, size_t size_hint,
                        bool thread_safe)
        : ComplexLeafBlueprint(field),
          _scores(WeakAndPriorityQueue::createHeap(scoresToTrack, thread_safe)),
          _scoreThreshold(scoreThreshold),
          _thresholdBoostFactor(thresholdBoostFactor),
          _scoresAdjustFrequency(queryeval::wand::DEFAULT_PARALLEL_WAND_SCORES_ADJUST_FREQUENCY),
          _weights(),
          _terms(),
          _attr(attr),
          _dictionary_snapshot(_attr.get_dictionary_snapshot()),
          _matching_phase(MatchingPhase::FIRST_PHASE) {
        _weights.reserve(size_hint);
        _terms.reserve(size_hint);
    }

    ~DirectWandBlueprint() override;

    void addTerm(const IDirectPostingStore::LookupKey& key, int32_t weight, HitEstimate& estimate) {
        IDirectPostingStore::LookupResult result = _attr.lookup(key, _dictionary_snapshot);
        HitEstimate                       childEst(result.posting_size, (result.posting_size == 0));
        if (!childEst.empty) {
            if (estimate.empty) {
                estimate = childEst;
            } else {
                estimate.estHits += childEst.estHits;
            }
            _weights.push_back(weight);
            _terms.push_back(result);
        }
    }
    void complete(HitEstimate estimate) { setEstimate(estimate); }

    double sort(queryeval::InFlow in_flow) override {
        resolve_strict(in_flow);
        return abs_cost();
    }

    queryeval::FlowStats calculate_flow_stats(uint32_t docid_limit) const override {
        using OrFlow = search::queryeval::OrFlow;
        using MyAdapter = attribute::DirectPostingStoreFlowStatsAdapter;
        double child_est = OrFlow::estimate_of(MyAdapter(docid_limit), _terms);
        double my_est = abs_to_rel_est(_scores->getScoresToTrack(), docid_limit);
        double est = (child_est + my_est) / 2.0;
        return {est, OrFlow::cost_of(MyAdapter(docid_limit), _terms, false),
                OrFlow::cost_of(MyAdapter(docid_limit), _terms, true) +
                    queryeval::flow::heap_cost(est, _terms.size())};
    }

    SearchIterator::UP createLeafSearch(const TermFieldMatchDataArray& tfmda) const override {
        CHECK(tfmda.size() == 1);
        if (_terms.empty()) {
            return std::make_unique<queryeval::EmptySearch>();
        }
        bool readonly_scores_heap = (_matching_phase != MatchingPhase::FIRST_PHASE);
        return queryeval::ParallelWeakAndSearch::create(
            *tfmda[0],
            queryeval::ParallelWeakAndSearch::MatchParams(*_scores, _scoreThreshold, _thresholdBoostFactor,
                                                          _scoresAdjustFrequency, get_docid_limit()),
            _weights, _terms, _attr, strict(), readonly_scores_heap);
    }
    std::unique_ptr<SearchIterator> createFilterSearchImpl(FilterConstraint constraint) const override;
    bool always_needs_unpack() const override { return true; }
    void set_matching_phase(MatchingPhase matching_phase) noexcept override;
};

DirectWandBlueprint::~DirectWandBlueprint() = default;

std::unique_ptr<SearchIterator> DirectWandBlueprint::createFilterSearchImpl(FilterConstraint constraint) const {
    if (constraint == Blueprint::FilterConstraint::UPPER_BOUND) {
        std::vector<DocidWithWeightIterator> iterators;
        iterators.reserve(_terms.size());
        for (const IDirectPostingStore::LookupResult& r : _terms) {
            _attr.create(r.posting_idx, iterators);
        }
        return attribute::MultiTermOrFilterSearch::create(std::move(iterators));
    } else {
        return std::make_unique<queryeval::EmptySearch>();
    }
}

void DirectWandBlueprint::set_matching_phase(MatchingPhase matching_phase) noexcept {
    Blueprint::set_matching_phase(matching_phase);
    _matching_phase = matching_phase;
    if (matching_phase != MatchingPhase::FIRST_PHASE) {
        /*
         * During first phase matching, the scores heap is adjusted by
         * the iterators. The minimum score is increased when the
         * scores heap is full while handling a matching document with
         * a higher score than the worst existing one.
         *
         * During later matching phases, only the original minimum
         * score is used, and the heap is not updated by the
         * iterators. This ensures that all documents considered a hit
         * by the first phase matching will also be considered as hits
         * by the later matching phases.
         */
        _scores->set_min_score(_scoreThreshold);
    }
}

bool AttributeFieldBlueprint::getRange(search::NumericRangeSpec& range_spec) const {
    if (_type == INT) {
        Int64Range range = _search_context->getAsIntegerTerm();
        range_spec.valid = true;
        range_spec.valid_integers = true;
        range_spec.lower_inclusive = true;
        range_spec.upper_inclusive = true;
        range_spec.int64_lower_limit = range.lower();
        range_spec.int64_upper_limit = range.upper();
        range_spec.fp_lower_limit = static_cast<double>(range.lower());
        range_spec.fp_upper_limit = static_cast<double>(range.upper());
        return true;
    } else if (_type == FLOAT) {
        DoubleRange range = _search_context->getAsDoubleTerm();
        range_spec.valid = true;
        range_spec.valid_integers = false;
        range_spec.lower_inclusive = true;
        range_spec.upper_inclusive = true;
        range_spec.fp_lower_limit = range.lower();
        range_spec.fp_upper_limit = range.upper();
        return true;
    }
    return false;
}

bool check_valid_diversity_attr(const IAttributeVector* attr) {
    if ((attr == nullptr) || attr->hasMultiValue()) {
        return false;
    }
    return (attr->hasEnum() || attr->isIntegerType() || attr->isFloatingPointType());
}

//-----------------------------------------------------------------------------

/**
 * Determines the correct Blueprint to use.
 **/
class CreateBlueprintVisitor : public CreateBlueprintVisitorHelper {
private:
    const FieldSpec&                    _field;
    const IAttributeVector&             _attr;
    const IDocidPostingStore*           _dps;
    const IDocidWithWeightPostingStore* _dwwps;
    std::string                         _scratchPad;

    bool has_always_btree_iterators_with_docid_and_weight() const {
        return (_dwwps != nullptr) && (_dwwps->has_always_btree_iterator());
    }

public:
    CreateBlueprintVisitor(Searchable& searchable, const IRequestContext& requestContext, const FieldSpec& field,
                           const IAttributeVector& attr, fef::MatchDataLayout& global_layout)
        : CreateBlueprintVisitorHelper(searchable, field, requestContext, global_layout),
          _field(field),
          _attr(attr),
          _dps(attr.as_docid_posting_store()),
          _dwwps(attr.as_docid_with_weight_posting_store()),
          _scratchPad() {}
    ~CreateBlueprintVisitor() override;

    template <class TermNode> void visitTerm(TermNode& n) {
        SearchContextParams scParams = createContextParams(_field.isFilter());
        scParams.fuzzy_matching_algorithm(getRequestContext().get_create_blueprint_params().fuzzy_matching_algorithm);
        try {
            const string stack = StackDumpCreator::create(n);
            setResult(std::make_unique<AttributeFieldBlueprint>(_field, _attr, stack, scParams));
        } catch (const vespalib::IllegalArgumentException& ex) {
            Issue::report(
                "Failed to create blueprint for term in attribute field '%s': %s. Returning empty blueprint",
                _field.getName().c_str(), ex.getMessage().c_str());
            setResult(std::make_unique<queryeval::EmptyBlueprint>(_field));
        }
    }

    void visitLocation(LocationTerm& node) {
        setResult(make_location_blueprint(_field, _attr, node.getTerm(), createContextParams(_field.isFilter())));
    }

    void visitPredicate(PredicateQuery& query) {
        const auto* attr = dynamic_cast<const PredicateAttribute*>(&_attr);
        if (!attr) {
            Issue::report("Trying to apply a PredicateQuery node to a non-predicate attribute.");
            setResult(std::make_unique<queryeval::EmptyBlueprint>(_field));
        } else {
            setResult(std::make_unique<PredicateBlueprint>(_field, *attr, query));
        }
    }

    void visit(NumberTerm& n) override { visitTerm(n); }
    void visit(LocationTerm& n) override { visitLocation(n); }
    void visit(PrefixTerm& n) override { visitTerm(n); }

    void visit(RangeTerm& n) override {
        const NumericRangeSpec* spec = n.getTerm().getSpec();
        SearchContextParams     scParams = createContextParams(_field.isFilter());

        if (spec && spec->with_diversity()) {
            const IAttributeVector* diversity(
                getRequestContext().getAttribute(std::string(spec->diversityAttribute)));
            if (!check_valid_diversity_attr(diversity)) {
                setResult(std::make_unique<queryeval::EmptyBlueprint>(_field));
                return;
            }
            scParams.diversityAttribute(diversity)
                .diversityCutoffGroups(spec->diversityCutoffGroups)
                .diversityCutoffStrict(spec->diversityCutoffStrict);
        }

        auto range_spec = spec ? std::make_unique<NumericRangeSpec>(*spec) : std::make_unique<NumericRangeSpec>();
        auto term = std::make_unique<streaming::QueryTerm>(QueryTermSimple::Type::WORD, "", std::move(range_spec));
        setResult(std::make_unique<AttributeFieldBlueprint>(_field, _attr, std::move(term), scParams));
    }

    void visit(StringRangeTerm& n) override {
        const auto& range = n.getTerm();
        auto spec_for_term = range ? std::make_unique<StringRangeSpec>(*range) : std::make_unique<StringRangeSpec>();
        auto term = std::make_unique<streaming::QueryTerm>(QueryTermSimple::Type::WORD, "", std::move(spec_for_term));
        setResult(std::make_unique<AttributeFieldBlueprint>(_field, _attr, std::move(term),
                                                            createContextParams(_field.isFilter())));
    }

    void visit(StringTerm& n) override { visitTerm(n); }
    void visit(SubstringTerm& n) override {
        query::SimpleRegExpTerm re(vespalib::RegexpUtil::make_from_substring(n.getTerm()), n.getView(), n.getId(),
                                   n.getWeight());
        visitTerm(re);
    }
    void visit(SuffixTerm& n) override {
        query::SimpleRegExpTerm re(vespalib::RegexpUtil::make_from_suffix(n.getTerm()), n.getView(), n.getId(),
                                   n.getWeight());
        visitTerm(re);
    }
    void visit(PredicateQuery& n) override { visitPredicate(n); }
    void visit(RegExpTerm& n) override { visitTerm(n); }

    template <typename BlueprintType> void createDirectMultiTerm(BlueprintType* bp, MultiTerm& n);

    template <typename WS> void createShallowWeightedSet(WS* bp, MultiTerm& n, const FieldSpec& fs, bool isInteger);

    static QueryTermSimple::UP extractTerm(std::string_view term_view, bool isInteger) {
        std::string term(term_view);
        if (isInteger) {
            return std::make_unique<QueryTermSimple>(term, QueryTermSimple::Type::WORD);
        }
        return std::make_unique<QueryTermUCS4>(term, QueryTermSimple::Type::WORD);
    }

    template <typename TermType, typename SearchType> void visit_wset_or_in_term(TermType& n) {
        if (_dps != nullptr) {
            auto* bp = new attribute::DirectMultiTermBlueprint<IDocidPostingStore, SearchType>(_field, _attr, *_dps,
                                                                                               n.getNumTerms());
            createDirectMultiTerm(bp, n);
        } else if (_dwwps != nullptr) {
            auto* bp = new attribute::DirectMultiTermBlueprint<IDocidWithWeightPostingStore, SearchType>(
                _field, _attr, *_dwwps, n.getNumTerms());
            createDirectMultiTerm(bp, n);
        } else {
            bool isSingleValue = !_attr.hasMultiValue();
            bool isString = (_attr.isStringType() && _attr.hasEnum());
            bool isInteger = _attr.isIntegerType();
            if (isSingleValue && (isString || isInteger)) {
                auto                ws = std::make_unique<AttributeWeightedSetBlueprint>(_field, _attr);
                SearchContextParams scParams = createContextParams();
                for (size_t i = 0; i < n.getNumTerms(); ++i) {
                    auto term = n.getAsString(i);
                    ws->addToken(_attr.createSearchContext(extractTerm(term.first, isInteger), scParams),
                                 term.second.percent());
                }
                setResult(std::move(ws));
            } else {
                auto* bp = new WeightedSetTermBlueprint(_field);
                createShallowWeightedSet(bp, n, _field, _attr.isIntegerType());
            }
        }
    }

    void visit(query::WeightedSetTerm& n) override {
        visit_wset_or_in_term<query::WeightedSetTerm, queryeval::WeightedSetTermSearch>(n);
    }

    void visit(query::DotProduct& n) override {
        if (has_always_btree_iterators_with_docid_and_weight()) {
            auto* bp =
                new attribute::DirectMultiTermBlueprint<IDocidWithWeightPostingStore, queryeval::DotProductSearch>(
                    _field, _attr, *_dwwps, n.getNumTerms());
            createDirectMultiTerm(bp, n);
        } else {
            auto* bp = new DotProductBlueprint(_field);
            createShallowWeightedSet(bp, n, _field, _attr.isIntegerType());
        }
    }

    void visit(query::WandTerm& n) override {
        if (has_always_btree_iterators_with_docid_and_weight()) {
            auto* bp =
                new DirectWandBlueprint(_field, *_dwwps, n.getTargetNumHits(), n.getScoreThreshold(),
                                        n.getThresholdBoostFactor(), n.getNumTerms(), is_search_multi_threaded());
            createDirectMultiTerm(bp, n);
        } else {
            auto* bp = new ParallelWeakAndBlueprint(_field, n.getTargetNumHits(), n.getScoreThreshold(),
                                                    n.getThresholdBoostFactor(), is_search_multi_threaded());
            createShallowWeightedSet(bp, n, _field, _attr.isIntegerType());
        }
    }

    void visit(query::InTerm& n) override { visit_wset_or_in_term<query::InTerm, attribute::InTermSearch>(n); }

    void fail_nearest_neighbor_term(query::NearestNeighborTerm& n, const std::string& error_msg) {
        Issue::report("NearestNeighborTerm(%s, %s): %s. Returning empty blueprint", _field.getName().c_str(),
                      n.get_query_tensor_name().c_str(), error_msg.c_str());
        setResult(std::make_unique<queryeval::EmptyBlueprint>(_field));
    }
    void visit(query::NearestNeighborTerm& n) override {
        const auto* query_tensor = getRequestContext().get_query_tensor(n.get_query_tensor_name());
        if (query_tensor == nullptr) {
            return fail_nearest_neighbor_term(n, "Query tensor was not found in request context");
        }
        try {
            const auto& params = getRequestContext().get_create_blueprint_params();
            const bool  quantize_query = n.get_quantize_query().value_or(params.quantize_query);
            auto        calc = tensor::DistanceCalculator::make_with_validation(_attr, *query_tensor, quantize_query);
            const auto& hnsw_params = n.get_hnsw_params();
            queryeval::NearestNeighborBlueprint::HnswParams blueprint_hnsw_params{
                .explore_additional_hits = n.get_explore_additional_hits(),
                .distance_threshold = n.get_distance_threshold(),
                .global_filter_lower_limit =
                    hnsw_params.approximate_threshold.value_or(params.global_filter_lower_limit),
                .global_filter_upper_limit =
                    hnsw_params.post_filter_threshold.value_or(params.global_filter_upper_limit),
                .filter_first_upper_limit =
                    hnsw_params.filter_first_threshold.value_or(params.filter_first_upper_limit),
                .filter_first_exploration =
                    hnsw_params.filter_first_exploration.value_or(params.filter_first_exploration),
                .exploration_slack = hnsw_params.exploration_slack.value_or(params.exploration_slack),
                .prefetch_tensors = hnsw_params.prefetch_tensors.value_or(params.prefetch_tensors),
                .target_hits_max_adjustment_factor =
                    hnsw_params.target_hits_max_adjustment_factor.value_or(params.target_hits_max_adjustment_factor)};
            setResult(std::make_unique<queryeval::NearestNeighborBlueprint>(
                _field, std::move(calc), n.get_target_num_hits(), n.get_allow_approximate(), quantize_query,
                blueprint_hnsw_params));
        } catch (const vespalib::IllegalArgumentException& ex) {
            return fail_nearest_neighbor_term(n, ex.getMessage());
        }
    }

    void visit(query::SparseTensorWandTerm& n) override {
        const auto* query_tensor = getRequestContext().get_query_tensor(n.get_query_tensor_name());
        if (query_tensor == nullptr) {
            Issue::report("SparseTensorWandTerm(%s, %s): Query tensor was not found in request context. "
                          "Returning empty blueprint",
                          _field.getName().c_str(), n.get_query_tensor_name().c_str());
            return setResult(std::make_unique<queryeval::EmptyBlueprint>(_field));
        }
        try {
            const auto& attr_tensor =
                queryeval::SparseTensorWandBlueprint::validate(_attr, *query_tensor, n.get_score_threshold());
            setResult(std::make_unique<queryeval::SparseTensorWandBlueprint>(
                _field, attr_tensor, *query_tensor, n.get_target_num_hits(), n.get_score_threshold()));
        } catch (const vespalib::IllegalArgumentException& ex) {
            Issue::report("SparseTensorWandTerm(%s, %s): %s. Returning empty blueprint", _field.getName().c_str(),
                          n.get_query_tensor_name().c_str(), ex.getMessage().c_str());
            setResult(std::make_unique<queryeval::EmptyBlueprint>(_field));
        }
    }

    void visit(query::SparseTensorDotProductTerm& n) override {
        try {
            const auto& attr_tensor = queryeval::SparseTensorDotProductBlueprint::validate(_attr);
            setResult(
                std::make_unique<queryeval::SparseTensorDotProductBlueprint>(_field, attr_tensor, n.get_labels()));
        } catch (const vespalib::IllegalArgumentException& ex) {
            Issue::report("SparseTensorDotProductTerm(%s): %s. Returning empty blueprint", _field.getName().c_str(),
                          ex.getMessage().c_str());
            setResult(std::make_unique<queryeval::EmptyBlueprint>(_field));
        }
    }

    void visit(query::FuzzyTerm& n) override { visitTerm(n); }
};

template <typename BlueprintType>
void CreateBlueprintVisitor::createDirectMultiTerm(BlueprintType* bp, MultiTerm& n) {
    Blueprint::UP          result(bp);
    Blueprint::HitEstimate estimate;
    for (uint32_t i(0); i < n.getNumTerms(); i++) {
        bp->addTerm(LookupKey(n, i), n.weight(i).percent(), estimate);
    }
    bp->complete(estimate);
    setResult(std::move(result));
}

template <typename WS>
void CreateBlueprintVisitor::createShallowWeightedSet(WS* bp, MultiTerm& n, const FieldSpec& fs, bool isInteger) {
    Blueprint::UP       result(bp);
    SearchContextParams scParams = createContextParams();
    bp->reserve(n.getNumTerms());
    Blueprint::HitEstimate estimate;
    for (uint32_t i(0); i < n.getNumTerms(); i++) {
        FieldSpecBase childfs = bp->getNextChildField(fs);
        auto          term = n.getAsString(i);
        bp->addTerm(std::make_unique<AttributeFieldBlueprint>(childfs, _attr, extractTerm(term.first, isInteger),
                                                              scParams.useBitVector(childfs.isFilter())),
                    term.second.percent(), estimate);
    }
    bp->complete(estimate);
    setResult(std::move(result));
}

CreateBlueprintVisitor::~CreateBlueprintVisitor() = default;

} // namespace

//-----------------------------------------------------------------------------

Blueprint::UP AttributeBlueprintFactory::createBlueprint(const IRequestContext& requestContext,
                                                         const FieldSpec& field, const query::Node& term,
                                                         fef::MatchDataLayout& global_layout) {
    const IAttributeVector* attr(requestContext.getAttribute(field.getName()));
    if (attr == nullptr) {
        Issue::report("attribute not found: %s", field.getName().c_str());
        return std::make_unique<queryeval::EmptyBlueprint>(field);
    }
    try {
        CreateBlueprintVisitor visitor(*this, requestContext, field, *attr, global_layout);
        const_cast<Node&>(term).accept(visitor);
        return visitor.getResult();
    } catch (const vespalib::UnsupportedOperationException& e) {
        Issue::report(e);
        return std::make_unique<queryeval::EmptyBlueprint>(field);
    }
}

} // namespace search
