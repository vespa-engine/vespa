// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "queryvisitor.h"

namespace search::query {

/**
 * By typedefing a (complete) set of subclasses to the query nodes in
 * a traits class, you can get the CustomTypeVisitor to visit those
 * types instead of their base classes.
 *
 * The traits class must define the following types:
 * And, AndNot, Equiv, NumberTerm, Near, ONear, Or,
 * Phrase, PrefixTerm, RangeTerm, StringRangeTerm, Rank, LabelWrapper, StringTerm, SubstringTerm,
 * SuffixTerm, WeakAnd, WeightedSetTerm, DotProduct, RegExpTerm
 *
 * See customtypevisitor_test.cpp for an example.
 *
 * Please note that your CustomTypeVisitor<T> subclass should NOT
 * implement any of the regular QueryVisitor member functions, as this
 * would interfere with the routing.
 */
template <class NodeTypes> class CustomTypeVisitor : public QueryVisitor {
public:
    virtual ~CustomTypeVisitor() = default;

    virtual void visit(typename NodeTypes::And&) = 0;
    virtual void visit(typename NodeTypes::AndNot&) = 0;
    virtual void visit(typename NodeTypes::Equiv&) = 0;
    virtual void visit(typename NodeTypes::NumberTerm&) = 0;
    virtual void visit(typename NodeTypes::LocationTerm&) = 0;
    virtual void visit(typename NodeTypes::Near&) = 0;
    virtual void visit(typename NodeTypes::ONear&) = 0;
    virtual void visit(typename NodeTypes::Or&) = 0;
    virtual void visit(typename NodeTypes::Phrase&) = 0;
    virtual void visit(typename NodeTypes::SameElement&) = 0;
    virtual void visit(typename NodeTypes::PrefixTerm&) = 0;
    virtual void visit(typename NodeTypes::RangeTerm&) = 0;
    virtual void visit(typename NodeTypes::StringRangeTerm&) = 0;
    virtual void visit(typename NodeTypes::Rank&) = 0;
    virtual void visit(typename NodeTypes::LabelWrapper&) = 0;
    virtual void visit(typename NodeTypes::StringTerm&) = 0;
    virtual void visit(typename NodeTypes::SubstringTerm&) = 0;
    virtual void visit(typename NodeTypes::SuffixTerm&) = 0;
    virtual void visit(typename NodeTypes::WeakAnd&) = 0;
    virtual void visit(typename NodeTypes::WeightedSetTerm&) = 0;
    virtual void visit(typename NodeTypes::DotProduct&) = 0;
    virtual void visit(typename NodeTypes::WandTerm&) = 0;
    virtual void visit(typename NodeTypes::PredicateQuery&) = 0;
    virtual void visit(typename NodeTypes::RegExpTerm&) = 0;
    virtual void visit(typename NodeTypes::NearestNeighborTerm&) = 0;
    virtual void visit(typename NodeTypes::SparseTensorWandTerm&) = 0;
    virtual void visit(typename NodeTypes::SparseTensorDotProductTerm&) = 0;
    virtual void visit(typename NodeTypes::TrueQueryNode&) = 0;
    virtual void visit(typename NodeTypes::FalseQueryNode&) = 0;
    virtual void visit(typename NodeTypes::FuzzyTerm&) = 0;
    virtual void visit(typename NodeTypes::InTerm&) = 0;
    virtual void visit(typename NodeTypes::WordAlternatives&) = 0;

private:
    // Route QueryVisit requests to the correct custom type.

    using TAnd = NodeTypes::And;
    using TAndNot = NodeTypes::AndNot;
    using TEquiv = NodeTypes::Equiv;
    using TNumberTerm = NodeTypes::NumberTerm;
    using TLocTrm = NodeTypes::LocationTerm;
    using TNear = NodeTypes::Near;
    using TONear = NodeTypes::ONear;
    using TOr = NodeTypes::Or;
    using TPhrase = NodeTypes::Phrase;
    using TSameElement = NodeTypes::SameElement;
    using TPrefixTerm = NodeTypes::PrefixTerm;
    using TRangeTerm = NodeTypes::RangeTerm;
    using TStringRangeTerm = NodeTypes::StringRangeTerm;
    using TRank = NodeTypes::Rank;
    using TLabelWrapper = NodeTypes::LabelWrapper;
    using TStringTerm = NodeTypes::StringTerm;
    using TSubstrTr = NodeTypes::SubstringTerm;
    using TSuffixTerm = NodeTypes::SuffixTerm;
    using TWeakAnd = NodeTypes::WeakAnd;
    using TWeightedSetTerm = NodeTypes::WeightedSetTerm;
    using TDotProduct = NodeTypes::DotProduct;
    using TWandTerm = NodeTypes::WandTerm;
    using TPredicateQuery = NodeTypes::PredicateQuery;
    using TRegExpTerm = NodeTypes::RegExpTerm;
    using TNearestNeighborTerm = NodeTypes::NearestNeighborTerm;
    using TSparseTensorWandTerm = NodeTypes::SparseTensorWandTerm;
    using TSparseTensorDotProductTerm = NodeTypes::SparseTensorDotProductTerm;
    using TTrueQueryNode = NodeTypes::TrueQueryNode;
    using TFalseQueryNode = NodeTypes::FalseQueryNode;
    using TFuzzyTerm = NodeTypes::FuzzyTerm;
    using TInTerm = NodeTypes::InTerm;
    using TWordAlternatives = NodeTypes::WordAlternatives;

    void visit(And& n) override { visit(static_cast<TAnd&>(n)); }
    void visit(AndNot& n) override { visit(static_cast<TAndNot&>(n)); }
    void visit(Equiv& n) override { visit(static_cast<TEquiv&>(n)); }
    void visit(NumberTerm& n) override { visit(static_cast<TNumberTerm&>(n)); }
    void visit(LocationTerm& n) override { visit(static_cast<TLocTrm&>(n)); }
    void visit(Near& n) override { visit(static_cast<TNear&>(n)); }
    void visit(ONear& n) override { visit(static_cast<TONear&>(n)); }
    void visit(Or& n) override { visit(static_cast<TOr&>(n)); }
    void visit(Phrase& n) override { visit(static_cast<TPhrase&>(n)); }
    void visit(SameElement& n) override { visit(static_cast<TSameElement&>(n)); }
    void visit(PrefixTerm& n) override { visit(static_cast<TPrefixTerm&>(n)); }
    void visit(RangeTerm& n) override { visit(static_cast<TRangeTerm&>(n)); }
    void visit(StringRangeTerm& n) override { visit(static_cast<TStringRangeTerm&>(n)); }
    void visit(Rank& n) override { visit(static_cast<TRank&>(n)); }
    void visit(LabelWrapper& n) override { visit(static_cast<TLabelWrapper&>(n)); }
    void visit(StringTerm& n) override { visit(static_cast<TStringTerm&>(n)); }
    void visit(SubstringTerm& n) override { visit(static_cast<TSubstrTr&>(n)); }
    void visit(SuffixTerm& n) override { visit(static_cast<TSuffixTerm&>(n)); }
    void visit(WeakAnd& n) override { visit(static_cast<TWeakAnd&>(n)); }
    void visit(WeightedSetTerm& n) override { visit(static_cast<TWeightedSetTerm&>(n)); }
    void visit(DotProduct& n) override { visit(static_cast<TDotProduct&>(n)); }
    void visit(WandTerm& n) override { visit(static_cast<TWandTerm&>(n)); }
    void visit(PredicateQuery& n) override { visit(static_cast<TPredicateQuery&>(n)); }
    void visit(RegExpTerm& n) override { visit(static_cast<TRegExpTerm&>(n)); }
    void visit(NearestNeighborTerm& n) override { visit(static_cast<TNearestNeighborTerm&>(n)); }
    void visit(SparseTensorWandTerm& n) override { visit(static_cast<TSparseTensorWandTerm&>(n)); }
    void visit(SparseTensorDotProductTerm& n) override { visit(static_cast<TSparseTensorDotProductTerm&>(n)); }
    void visit(TrueQueryNode& n) override { visit(static_cast<TTrueQueryNode&>(n)); }
    void visit(FalseQueryNode& n) override { visit(static_cast<TFalseQueryNode&>(n)); }
    void visit(FuzzyTerm& n) override { visit(static_cast<TFuzzyTerm&>(n)); }
    void visit(InTerm& n) override { visit(static_cast<TInTerm&>(n)); }
    void visit(WordAlternatives& n) override { visit(static_cast<TWordAlternatives&>(n)); }
};

} // namespace search::query
