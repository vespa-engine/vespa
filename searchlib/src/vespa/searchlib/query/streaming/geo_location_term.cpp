// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "geo_location_term.h"

#include <vespa/searchlib/common/geo_location.h>
#include <vespa/searchlib/fef/itermdata.h>
#include <vespa/searchlib/fef/itermfielddata.h>
#include <vespa/searchlib/fef/matchdata.h>

#include <algorithm>

using search::common::ElementIds;
using search::common::GeoLocation;

namespace search::streaming {

GeoLocationTerm::GeoLocationTerm(std::unique_ptr<QueryNodeResultBase> result_base, string_view term, string index)
    : QueryTerm(std::move(result_base), term, std::move(index), Type::GEO_LOCATION, Normalizing::NONE),
      _sq_distances() {
}

GeoLocationTerm::~GeoLocationTerm() = default;

void GeoLocationTerm::reset() {
    QueryTerm::reset();
    _sq_distances.clear();
}

GeoLocationTerm* GeoLocationTerm::as_geo_location_term() noexcept {
    return this;
}

void GeoLocationTerm::add_sq_distance(uint32_t field_id, uint64_t sq_distance) {
    auto itr = std::find_if(_sq_distances.begin(), _sq_distances.end(),
                            [field_id](const auto& entry) { return entry.first == field_id; });
    if (itr == _sq_distances.end()) {
        _sq_distances.emplace_back(field_id, sq_distance);
    } else {
        itr->second = std::min(itr->second, sq_distance);
    }
}

void GeoLocationTerm::unpack_raw_scores(uint32_t docid, const fef::ITermData& td, fef::MatchData& match_data) {
    // As in indexed search, a geo location term only gives a raw score, never positions: mixing the two in the
    // same match data across documents would corrupt it. A field with hits but no distance gets no match data.
    // This does not matter in practice: hits are only added by the geo position field searcher, which reports
    // the distance with each one. Another field searcher would need the term (e.g. through a fieldset that also
    // holds non-position fields) and a match on the encoded location string.
    for (size_t i = 0; i < td.numFields(); ++i) {
        const auto& tfd = td.field(i);
        auto        itr = std::find_if(_sq_distances.begin(), _sq_distances.end(),
                                       [&tfd](const auto& entry) { return entry.first == tfd.getFieldId(); });
        if (itr != _sq_distances.end()) {
            auto* tmd = match_data.resolveTermField(tfd.getHandle());
            if (tmd != nullptr) {
                tmd->setRawScore(docid, GeoLocation::raw_score(itr->second));
            }
        }
    }
}

void GeoLocationTerm::unpack_match_data(uint32_t docid, const fef::ITermData& td, fef::MatchData& match_data,
                                        const fef::IIndexEnvironment&, ElementIds) {
    // The element ids are not used: the distances are kept per field, not per element. Under sameElement, the raw
    // score is that of the closest position in any element, also one that sameElement did not match. This only
    // matters in streaming search, for a position field inside an array of struct (which streaming search can
    // search, unlike indexed search) searched with sameElement.
    unpack_raw_scores(docid, td, match_data);
}

void GeoLocationTerm::unpack_match_data(uint32_t docid, const fef::ITermData& td, fef::MatchData& match_data,
                                        const fef::IIndexEnvironment&, std::span<const queryeval::MatchSpan>) {
    // Below near / onear, give the raw score as elsewhere (and not positions), even though a geo location term
    // cannot be a child of near / onear in YQL.
    unpack_raw_scores(docid, td, match_data);
}

} // namespace search::streaming
