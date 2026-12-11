// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
#pragma once

#include "fieldsearcher.h"

#include <vespa/searchlib/common/geo_location.h>

#include <optional>

namespace vsm {

class GeoPosFieldSearcher : public FieldSearcher {
public:
    GeoPosFieldSearcher(FieldIdT fId);
    ~GeoPosFieldSearcher() override;
    void prepare(search::streaming::QueryTermList& qtl, const SharedSearcherBuf& buf,
                 const vsm::FieldPathMapT& field_paths, search::fef::IQueryEnvironment& query_env) override;
    void onValue(const document::FieldValue& fv) override;
    void onStructValue(const document::StructFieldValue& fv) override;
    std::unique_ptr<FieldSearcher> duplicate() const override;

protected:
    using GeoLocation = search::common::GeoLocation;
    class GeoPosInfo : public GeoLocation {
    public:
        explicit GeoPosInfo(GeoLocation loc) noexcept : GeoLocation(std::move(loc)) {}
    };
    // The position in a struct field value with x and y (microdegrees of longitude and latitude)
    static std::optional<GeoLocation::Point> get_point(const document::StructFieldValue& fv);
    using GeoPosInfoListT = std::vector<GeoPosInfo>;
    GeoPosInfoListT _geoPosTerm;
};

} // namespace vsm
