// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "simplequery.h"

namespace search::query {

SimpleTrue::~SimpleTrue() = default;

SimpleFalse::~SimpleFalse() = default;

SimpleAnd::~SimpleAnd() = default;

SimpleAndNot::~SimpleAndNot() = default;

SimpleNear::~SimpleNear() = default;

SimpleONear::~SimpleONear() = default;

SimpleOr::~SimpleOr() = default;

SimpleWeakAnd::~SimpleWeakAnd() = default;

SimpleEquiv::~SimpleEquiv() = default;

SimplePhrase::~SimplePhrase() = default;

SimpleSameElement::~SimpleSameElement() = default;

SimpleWeightedSetTerm::~SimpleWeightedSetTerm() = default;

SimpleDotProduct::~SimpleDotProduct() = default;

SimpleWandTerm::~SimpleWandTerm() = default;

SimpleRank::~SimpleRank() = default;
SimpleLabelWrapper::~SimpleLabelWrapper() = default;

SimpleNumberTerm::~SimpleNumberTerm() = default;

SimpleLocationTerm::~SimpleLocationTerm() = default;

SimplePrefixTerm::~SimplePrefixTerm() = default;

SimpleRangeTerm::~SimpleRangeTerm() = default;
SimpleStringRangeTerm::~SimpleStringRangeTerm() = default;

SimpleStringTerm::~SimpleStringTerm() = default;

SimpleSubstringTerm::~SimpleSubstringTerm() = default;

SimpleSuffixTerm::~SimpleSuffixTerm() = default;

SimplePredicateQuery::~SimplePredicateQuery() = default;

SimpleRegExpTerm::~SimpleRegExpTerm() = default;

SimpleNearestNeighborTerm::~SimpleNearestNeighborTerm() = default;

SimpleSparseTensorWandTerm::~SimpleSparseTensorWandTerm() = default;

SimpleSparseTensorDotProductTerm::~SimpleSparseTensorDotProductTerm() = default;

SimpleFuzzyTerm::~SimpleFuzzyTerm() = default;

SimpleInTerm::~SimpleInTerm() = default;

SimpleWordAlternatives::~SimpleWordAlternatives() = default;

} // namespace search::query
