// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "queryterm.h"

#include <utility>
#include <vector>

namespace search::streaming {

/*
 * Geo location term for streaming search. The term string is the location, which the field searcher parses.
 * The field searcher reports the squared distance (in microdegrees, as given by GeoLocation::sq_distance_to)
 * of each matching document position; when unpacking, the closest one per field gives the raw score
 * 1 / (1 + distance in km), as with the geo location term in indexed search.
 */
class GeoLocationTerm : public QueryTerm {
    // field id, smallest squared distance in that field for the current document
    std::vector<std::pair<uint32_t, uint64_t>> _sq_distances;

    void unpack_raw_scores(uint32_t docid, const fef::ITermData& td, fef::MatchData& match_data);

public:
    using QueryTerm::unpack_match_data;
    GeoLocationTerm(std::unique_ptr<QueryNodeResultBase> result_base, string_view term, string index);
    ~GeoLocationTerm() override;
    void reset() override;
    GeoLocationTerm* as_geo_location_term() noexcept override;
    // Reports a matching document position in the given field, at the given squared distance
    void add_sq_distance(uint32_t field_id, uint64_t sq_distance);
    const std::vector<std::pair<uint32_t, uint64_t>>& get_sq_distances() const noexcept { return _sq_distances; }
    void unpack_match_data(uint32_t docid, const fef::ITermData& td, fef::MatchData& match_data,
                           const fef::IIndexEnvironment& index_env, search::common::ElementIds element_ids) override;
    void unpack_match_data(uint32_t docid, const fef::ITermData& td, fef::MatchData& match_data,
                           const fef::IIndexEnvironment&         index_env,
                           std::span<const queryeval::MatchSpan> match_spans) override;
};

} // namespace search::streaming
