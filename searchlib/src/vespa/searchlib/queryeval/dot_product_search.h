// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "multisearch.h"

#include <vespa/searchlib/attribute/posting_iterator_pack.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/fef/termfieldmatchdataarray.h>
#include <vespa/vespalib/util/priority_queue.h>

#include <functional>
#include <variant>
#include <vector>

namespace search::fef {
class TermFieldMatchData;
}

namespace search::queryeval {

/**
 * Search iterator for a sparse dot product, based on a set of child
 * search iterators.
 *
 * This class is a base class for a set of different instantiations of
 * DotProductSearchImpl, defined in the .cpp-file.
 */
class DotProductSearch : public SearchIterator {
protected:
    DotProductSearch() {}

public:
    static constexpr bool filter_search = false;
    static constexpr bool require_btree_iterators = false;
    static constexpr bool supports_hash_filter = false;

    // TODO: use MultiSearch::Children to pass ownership
    static SearchIterator::UP create(const std::vector<SearchIterator*>& children,
                                     search::fef::TermFieldMatchData& tmd, bool act_as_filter,
                                     const std::vector<fef::TermFieldMatchData*>& childMatch,
                                     const std::vector<int32_t>& weights, fef::MatchData::UP md);

    // The weights vector must outlive the returned iterator, unless ownership is passed.
    static SearchIterator::UP
    create(search::fef::TermFieldMatchData& tmd, bool act_as_filter,
           std::variant<std::reference_wrapper<const std::vector<int32_t>>, std::vector<int32_t>> weights,
           std::vector<DocidWithWeightIterator>&&                                                 iterators);

    // Posting lists with float weights (label postings of a tensor attribute) and double query weights.
    // The weights vector must outlive the returned iterator.
    static SearchIterator::UP create(search::fef::TermFieldMatchData& tmd, bool act_as_filter,
                                     const std::vector<double>&                  weights,
                                     std::vector<DocidWithFloatWeightIterator>&& iterators);
};

} // namespace search::queryeval
