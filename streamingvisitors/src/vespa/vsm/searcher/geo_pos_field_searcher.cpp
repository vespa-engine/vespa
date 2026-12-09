// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "geo_pos_field_searcher.h"

#include <vespa/document/fieldvalue/arrayfieldvalue.h>
#include <vespa/document/fieldvalue/structfieldvalue.h>
#include <vespa/searchlib/common/geo_location_parser.h>
#include <vespa/searchlib/query/streaming/geo_location_term.h>
#include <vespa/vespalib/util/exception.h>
#include <vespa/vespalib/util/issue.h>

#include <vespa/log/log.h>
LOG_SETUP(".vsm.searcher.geo_pos_field_searcher");

using search::common::GeoLocation;
using search::common::GeoLocationParser;
using search::streaming::QueryTerm;
using search::streaming::QueryTermList;

namespace vsm {

std::unique_ptr<FieldSearcher> GeoPosFieldSearcher::duplicate() const {
    return std::make_unique<GeoPosFieldSearcher>(*this);
}

GeoPosFieldSearcher::GeoPosFieldSearcher(FieldIdT fId) : FieldSearcher(fId), _geoPosTerm() {
}

GeoPosFieldSearcher::~GeoPosFieldSearcher() {
}

void GeoPosFieldSearcher::prepare(search::streaming::QueryTermList& qtl, const SharedSearcherBuf& buf,
                                  const vsm::FieldPathMapT& field_paths, search::fef::IQueryEnvironment& query_env) {
    _geoPosTerm.clear();
    FieldSearcher::prepare(qtl, buf, field_paths, query_env);
    for (auto qt : qtl) {
        const std::string& str = qt->getTermString();
        GeoLocationParser  parser;
        bool               valid = parser.parseNoField(str);
        if (!valid) {
            vespalib::Issue::report("invalid position in term: %s", str.c_str());
        }
        _geoPosTerm.emplace_back(parser.getGeoLocation());
    }
}

void GeoPosFieldSearcher::onValue(const document::FieldValue& fv) {
    LOG(spam, "ignore field value '%s'", fv.toString().c_str());
}

void GeoPosFieldSearcher::onStructValue(const document::StructFieldValue& fv) {
    auto   point = get_point(fv);
    size_t num_terms = _geoPosTerm.size();
    for (size_t j = 0; j < num_terms; ++j) {
        const GeoPosInfo& gpi = _geoPosTerm[j];
        if (point.has_value() && gpi.valid() && gpi.inside_limit(point.value())) {
            addHit(*_qtl[j], 0);
            // The distance gives the raw score of the term, as in indexed search
            if (auto* geo_term = _qtl[j]->as_geo_location_term(); geo_term != nullptr) {
                geo_term->add_sq_distance(field(), gpi.sq_distance_to(point.value()));
            }
        }
    }
    set_element_length(1);
}

std::optional<search::common::GeoLocation::Point>
GeoPosFieldSearcher::get_point(const document::StructFieldValue& sfv) {
    try {
        auto xv = sfv.getValue("x");
        auto yv = sfv.getValue("y");
        if (xv && yv) {
            return GeoLocation::Point{xv->getAsInt(), yv->getAsInt()};
        }
    } catch (const vespalib::Exception& e) {
        vespalib::Issue::report("bad fieldvalue for GeoPosFieldSearcher: %s", e.getMessage().c_str());
    }
    return std::nullopt;
}

} // namespace vsm
