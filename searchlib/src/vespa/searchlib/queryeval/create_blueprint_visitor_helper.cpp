// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "create_blueprint_visitor_helper.h"

#include "dot_product_blueprint.h"
#include "equiv_blueprint.h"
#include "get_weight_from_node.h"
#include "irequestcontext.h"
#include "leaf_blueprints.h"
#include "simple_phrase_blueprint.h"
#include "split_float.h"
#include "wand/parallel_weak_and_blueprint.h"
#include "weighted_set_term_blueprint.h"

#include <vespa/log/logf.h>
LOG_SETUP(".queryeval.create_blueprint_visitor_helper");

namespace search::queryeval {

CreateBlueprintVisitorHelper::CreateBlueprintVisitorHelper(Searchable& searchable, const FieldSpec& field,
                                                           const IRequestContext& requestContext,
                                                           fef::MatchDataLayout&  global_layout)
    : _requestContext(requestContext),
      _searchable(searchable),
      _field(field),
      _global_layout(global_layout),
      _result() {
}

CreateBlueprintVisitorHelper::~CreateBlueprintVisitorHelper() = default;

bool CreateBlueprintVisitorHelper::is_search_multi_threaded() const noexcept {
    return getRequestContext().thread_bundle().size() > 1;
}

attribute::SearchContextParams CreateBlueprintVisitorHelper::createContextParams() const {
    return attribute::SearchContextParams().metaStoreReadGuard(_requestContext.getMetaStoreReadGuard());
}
attribute::SearchContextParams CreateBlueprintVisitorHelper::createContextParams(bool useBitVector) const {
    return createContextParams().useBitVector(useBitVector);
}

Blueprint::UP CreateBlueprintVisitorHelper::getResult() {
    return _result ? std::move(_result) : std::make_unique<EmptyBlueprint>(_field);
}

void CreateBlueprintVisitorHelper::visitPhrase(query::Phrase& n) {
    auto phrase = std::make_unique<SimplePhraseBlueprint>(_field, n.is_expensive());
    for (const query::Node* child : n.getChildren()) {
        const query::Term* term = dynamic_cast<const query::Term*>(child);
        if (!term) {
            LOGF(warning, "unexpected non-term inside phrase");
            setResult(std::make_unique<EmptyBlueprint>());
            return;
        }
        FieldSpecList        fields;
        FieldSpec            inner = term->inner_field_spec(_field);
        fef::TermFieldHandle handle = inner.getHandle();
        if (handle == fef::IllegalHandle) {
            inner = SimplePhraseBlueprint::next_child_field(_field, _global_layout);
        }
        fields.add(inner);
        phrase->addTerm(_searchable.createBlueprint(_requestContext, fields, *child, _global_layout));
    }
    setResult(std::move(phrase));
}

void CreateBlueprintVisitorHelper::visitWordAlternatives(query::WordAlternatives& n) {
    std::vector<std::unique_ptr<Blueprint>> blueprints;
    const auto&                             children = n.getChildren();
    for (const auto& child : children) {
        FieldSpec            inner = child->inner_field_spec(_field);
        fef::TermFieldHandle handle = inner.getHandle();
        if (handle == fef::IllegalHandle) {
            LOGF(debug, "no handle yet for child of WordAlternatives, allocating");
            inner = SimplePhraseBlueprint::next_child_field(_field, _global_layout);
        }
        blueprints.emplace_back(_searchable.createBlueprint(_requestContext, inner, *child, _global_layout));
    }
    double            eqw = n.getWeight().percent();
    FieldSpecBaseList fields;
    fields.add(_field);
    auto eq = std::make_unique<EquivBlueprint>(fields, EquivBlueprint::allocate_outside_equiv_tag{});
    for (size_t i = 0; i < children.size(); ++i) {
        double w = children[i]->getWeight().percent();
        eq->addTerm(std::move(blueprints[i]), w / eqw);
    }
    setResult(std::move(eq));
}

void CreateBlueprintVisitorHelper::handleNumberTermAsText(query::NumberTerm& n) {
    std::string           termStr = termAsString(n);
    queryeval::SplitFloat splitter(termStr);
    if (splitter.parts() > 1) {
        query::SimplePhrase phraseNode(n.getView(), n.getId(), n.getWeight());
        phraseNode.setStateFrom(n);
        for (size_t i = 0; i < splitter.parts(); ++i) {
            phraseNode.append(
                std::make_unique<query::SimpleStringTerm>(splitter.getPart(i), "", 0, query::Weight(0)));
        }
        visitPhrase(phraseNode);
    } else {
        if (splitter.parts() == 1) {
            termStr = splitter.getPart(0);
        }
        query::SimpleStringTerm stringNode(termStr, n.getView(), n.getId(), n.getWeight());
        stringNode.setStateFrom(n);
        visit(stringNode);
    }
}

template <typename WS, typename NODE>
void CreateBlueprintVisitorHelper::createWeightedSet(std::unique_ptr<WS> bp, NODE& n) {
    bp->reserve(n.getNumTerms());
    Blueprint::HitEstimate estimate;
    FieldSpec              childField(_field);
    for (size_t i = 0; i < n.getNumTerms(); ++i) {
        auto                    term = n.getAsString(i);
        query::SimpleStringTerm node(std::string(term.first), n.getView(), 0, term.second); // TODO Temporary
        childField.setBase(bp->getNextChildField(_field));
        bp->addTerm(_searchable.createBlueprint(_requestContext, childField, node, _global_layout),
                    term.second.percent(), estimate);
    }
    bp->complete(estimate);
    setResult(std::move(bp));
}

void CreateBlueprintVisitorHelper::visitWeightedSetTerm(query::WeightedSetTerm& n) {
    createWeightedSet(std::make_unique<WeightedSetTermBlueprint>(_field), n);
}

void CreateBlueprintVisitorHelper::visitDotProduct(query::DotProduct& n) {
    createWeightedSet(std::make_unique<DotProductBlueprint>(_field), n);
}

void CreateBlueprintVisitorHelper::visitWandTerm(query::WandTerm& n) {
    createWeightedSet(std::make_unique<ParallelWeakAndBlueprint>(_field, n.getTargetNumHits(), n.getScoreThreshold(),
                                                                 n.getThresholdBoostFactor(),
                                                                 is_search_multi_threaded()),
                      n);
}

void CreateBlueprintVisitorHelper::visitInTerm(query::InTerm& n) {
    createWeightedSet(std::make_unique<WeightedSetTermBlueprint>(_field), n);
}

void CreateBlueprintVisitorHelper::visit(query::TrueQueryNode&) {
    setResult(std::make_unique<AlwaysTrueBlueprint>());
}

void CreateBlueprintVisitorHelper::visit(query::FalseQueryNode&) {
    setResult(std::make_unique<EmptyBlueprint>());
}

} // namespace search::queryeval
