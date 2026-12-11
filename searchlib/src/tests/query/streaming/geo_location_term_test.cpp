// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/searchlib/common/geo_location.h>
#include <vespa/searchlib/common/serialized_query_tree.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/fef/matchdatalayout.h>
#include <vespa/searchlib/fef/test/indexenvironment.h>
#include <vespa/searchlib/query/streaming/geo_location_term.h>
#include <vespa/searchlib/query/streaming/query.h>
#include <vespa/searchlib/query/streaming/query_term_data.h>
#include <vespa/searchlib/query/tree/location.h>
#include <vespa/searchlib/query/tree/querybuilder.h>
#include <vespa/searchlib/query/tree/simplequery.h>
#include <vespa/searchlib/query/tree/stackdumpcreator.h>
#include <vespa/vespalib/gtest/gtest.h>

#include <numbers>

using search::common::ElementIds;
using search::common::GeoLocation;
using search::fef::MatchData;
using search::fef::MatchDataLayout;
using search::fef::TermFieldHandle;
using search::fef::TermFieldMatchData;
using search::fef::test::IndexEnvironment;
using search::query::Location;
using search::query::QueryBuilder;
using search::query::SimpleQueryNodeTypes;
using search::query::StackDumpCreator;
using search::query::Weight;
using search::queryeval::MatchSpan;
using search::streaming::GeoLocationTerm;
using search::streaming::Query;
using search::streaming::QueryTermData;
using search::streaming::QueryTermDataFactory;
using search::streaming::QueryTermList;

namespace {

constexpr uint32_t field_a = 12;
constexpr uint32_t field_b = 13;
// One degree of latitude, in microdegrees
constexpr uint64_t one_degree = 1000000;

} // namespace

class GeoLocationTermTest : public testing::Test {
protected:
    QueryTermDataFactory   _factory;
    std::unique_ptr<Query> _query;
    GeoLocationTerm*       _term;
    MatchData::UP          _md;
    TermFieldMatchData*    _tfmd_a;
    TermFieldMatchData*    _tfmd_b;
    IndexEnvironment       _index_env;

    GeoLocationTermTest();
    ~GeoLocationTermTest() override;

    void unpack(uint32_t docid) { _term->unpack_match_data(docid, *_md, _index_env, ElementIds::select_all()); }
};

GeoLocationTermTest::GeoLocationTermTest()
    : testing::Test(),
      _factory(nullptr, nullptr),
      _query(),
      _term(nullptr),
      _md(),
      _tfmd_a(nullptr),
      _tfmd_b(nullptr),
      _index_env() {
    QueryBuilder<SimpleQueryNodeTypes> builder;
    builder.addLocationTerm(Location(Location::Point{10400000, 63000000}, 40000, 0), "location", 42, Weight(100));
    auto node = builder.build();
    _query = std::make_unique<Query>(_factory, *StackDumpCreator::createSerializedQueryTree(*node));
    QueryTermList terms;
    _query->getLeaves(terms);
    EXPECT_EQ(1u, terms.size());
    _term = terms.front()->as_geo_location_term();
    EXPECT_NE(nullptr, _term);
    EXPECT_EQ(42, _term->uniqueId());
    auto&           td = static_cast<QueryTermData&>(_term->getQueryItem()).getTermData();
    MatchDataLayout mdl;
    TermFieldHandle handle_a = mdl.allocTermField(field_a);
    TermFieldHandle handle_b = mdl.allocTermField(field_b);
    td.addField(field_a).setHandle(handle_a);
    td.addField(field_b).setHandle(handle_b);
    _md = mdl.createMatchData();
    _tfmd_a = _md->resolveTermField(handle_a);
    _tfmd_b = _md->resolveTermField(handle_b);
}

GeoLocationTermTest::~GeoLocationTermTest() = default;

TEST(GeoLocationTest, raw_score_is_one_over_one_plus_distance_in_km) {
    EXPECT_EQ(1.0, GeoLocation::raw_score(0));
    double km_per_degree = 6371.0088 * std::numbers::pi / 180.0;
    EXPECT_NEAR(1.0 / (1.0 + km_per_degree), GeoLocation::raw_score(one_degree * one_degree), 1e-12);
    EXPECT_NEAR(1.0 / (1.0 + 5 * km_per_degree), GeoLocation::raw_score(25 * one_degree * one_degree), 1e-12);
}

TEST_F(GeoLocationTermTest, no_match_gives_no_match_data) {
    unpack(1);
    EXPECT_TRUE(_tfmd_a->has_invalid_docid());
    EXPECT_TRUE(_tfmd_b->has_invalid_docid());
}

TEST_F(GeoLocationTermTest, closest_position_in_each_field_gives_the_raw_score) {
    _term->add(field_a, 0, 1, 0);
    _term->add_sq_distance(field_a, 4 * one_degree * one_degree);
    _term->add(field_a, 1, 1, 0);
    _term->add_sq_distance(field_a, one_degree * one_degree);
    _term->add(field_a, 2, 1, 0);
    _term->add_sq_distance(field_a, 9 * one_degree * one_degree);
    unpack(2);
    EXPECT_TRUE(_tfmd_a->has_ranking_data(2));
    EXPECT_EQ(GeoLocation::raw_score(one_degree * one_degree), _tfmd_a->getRawScore());
    EXPECT_FALSE(_tfmd_b->has_ranking_data(2)); // no match in this field
}

TEST_F(GeoLocationTermTest, raw_score_is_set_per_field) {
    _term->add(field_a, 0, 1, 0);
    _term->add_sq_distance(field_a, one_degree * one_degree);
    _term->add(field_b, 0, 1, 0);
    _term->add_sq_distance(field_b, 0);
    unpack(3);
    EXPECT_EQ(GeoLocation::raw_score(one_degree * one_degree), _tfmd_a->getRawScore());
    EXPECT_TRUE(_tfmd_b->has_ranking_data(3));
    EXPECT_EQ(1.0, _tfmd_b->getRawScore());
}

TEST_F(GeoLocationTermTest, reset_forgets_distances) {
    _term->add(field_a, 0, 1, 0);
    _term->add_sq_distance(field_a, one_degree * one_degree);
    _term->reset();
    EXPECT_TRUE(_term->get_sq_distances().empty());
    unpack(4);
    EXPECT_FALSE(_tfmd_a->has_ranking_data(4));
}

TEST_F(GeoLocationTermTest, hits_without_distances_give_no_match_data) {
    _term->add(field_a, 0, 1, 0);
    _term->add(field_b, 0, 1, 0);
    _term->add_sq_distance(field_b, 0);
    unpack(5);
    EXPECT_FALSE(_tfmd_a->has_ranking_data(5));
    EXPECT_TRUE(_tfmd_b->has_ranking_data(5));
    EXPECT_EQ(1.0, _tfmd_b->getRawScore());
}

TEST_F(GeoLocationTermTest, unpack_with_match_spans_gives_the_raw_score) {
    _term->add(field_a, 0, 1, 0);
    _term->add_sq_distance(field_a, one_degree * one_degree);
    _term->unpack_match_data(6, *_md, _index_env, std::span<const MatchSpan>());
    EXPECT_TRUE(_tfmd_a->has_ranking_data(6));
    EXPECT_EQ(GeoLocation::raw_score(one_degree * one_degree), _tfmd_a->getRawScore());
}
