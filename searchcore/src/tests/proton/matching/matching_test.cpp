// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/check_require.h>
#include <vespa/document/base/globalid.h>
#include <vespa/eval/eval/simple_value.h>
#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/searchcore/grouping/groupingcontext.h>
#include <vespa/searchcore/proton/bucketdb/bucket_db_owner.h>
#include <vespa/searchcore/proton/documentmetastore/documentmetastore.h>
#include <vespa/searchcore/proton/matching/fakesearchcontext.h>
#include <vespa/searchcore/proton/matching/match_params.h>
#include <vespa/searchcore/proton/matching/match_tools.h>
#include <vespa/searchcore/proton/matching/matcher.h>
#include <vespa/searchcore/proton/matching/querynodes.h>
#include <vespa/searchcore/proton/matching/result_processor.h>
#include <vespa/searchcore/proton/matching/sessionmanager.h>
#include <vespa/searchcore/proton/matching/viewresolver.h>
#include <vespa/searchcore/proton/test/bucketfactory.h>
#include <vespa/searchlib/aggregation/grouping.h>
#include <vespa/searchlib/aggregation/perdocexpression.h>
#include <vespa/searchlib/aggregation/sumaggregationresult.h>
#include <vespa/searchlib/attribute/extendableattributes.h>
#include <vespa/searchlib/common/converters.h>
#include <vespa/searchlib/engine/docsumreply.h>
#include <vespa/searchlib/engine/docsumrequest.h>
#include <vespa/searchlib/engine/searchreply.h>
#include <vespa/searchlib/engine/searchrequest.h>
#include <vespa/searchlib/fef/element_gap.h>
#include <vespa/searchlib/fef/i_ranking_assets_repo.h>
#include <vespa/searchlib/fef/indexproperties.h>
#include <vespa/searchlib/fef/properties.h>
#include <vespa/searchlib/fef/ranksetup.h>
#include <vespa/searchlib/fef/test/indexenvironment.h>
#include <vespa/searchlib/query/tree/query_to_protobuf.h>
#include <vespa/searchlib/query/tree/querybuilder.h>
#include <vespa/searchlib/query/tree/stackdumpcreator.h>
#include <vespa/searchlib/query/tree/string_term_vector.h>
#include <vespa/searchlib/queryeval/fake_index.h>
#include <vespa/searchlib/queryeval/isourceselector.h>
#include <vespa/searchlib/queryeval/leaf_blueprints.h>
#include <vespa/searchlib/queryeval/posting_list_prefetch.h>
#include <vespa/searchlib/test/mock_attribute_context.h>
#include <vespa/vespalib/data/slime/slime.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/objects/nbostream.h>
#include <vespa/vespalib/stllike/asciistream.h>
#include <vespa/vespalib/util/featureset.h>
#include <vespa/vespalib/util/limited_thread_bundle_wrapper.h>
#include <vespa/vespalib/util/simple_thread_bundle.h>
#include <vespa/vespalib/util/testclock.h>

#include <atomic>
#include <chrono>
#include <format>
#include <initializer_list>
#include <map>
#include <optional>
#include <string_view>
#include <thread>

#include <vespa/log/log.h>
LOG_SETUP("matching_test");

using namespace proton::matching;
using namespace proton;
using namespace search::aggregation;
using namespace search::attribute;
using namespace search::engine;
using namespace search::expression;
using namespace search::fef::indexproperties::matching;
using namespace search::fef;
using namespace search::grouping;
using namespace search::index;
using namespace search::query;
using namespace search::queryeval;
using namespace search;

using search::attribute::test::MockAttributeContext;
using search::common::sortspec::ParsedSortSpec;
using search::fef::indexproperties::hitcollector::FirstPhaseRankScoreDropLimit;
using search::fef::indexproperties::hitcollector::HeapSize;
using search::fef::indexproperties::hitcollector::SecondPhaseRankScoreDropLimit;
using search::index::schema::DataType;
using storage::spi::Timestamp;
using vespalib::FeatureSet;
using vespalib::nbostream;
using vespalib::eval::SimpleValue;
using vespalib::eval::TensorSpec;

constexpr uint32_t NUM_DOCS = 1000;

// poll until pred is true; false if it did not happen within a generous deadline
template <typename Pred> bool wait_until(Pred pred) {
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(30);
    while (!pred()) {
        if (std::chrono::steady_clock::now() > deadline) {
            return false;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}

class MatchingTestSharedState {
    std::unique_ptr<vespalib::SimpleThreadBundle> _thread_bundle;
    std::unique_ptr<MockAttributeContext>         _attribute_context;
    std::unique_ptr<DocumentMetaStore>            _meta_store;

public:
    static constexpr size_t max_threads = 75;
    MatchingTestSharedState();
    ~MatchingTestSharedState();
    vespalib::ThreadBundle& thread_bundle();
    IAttributeContext& attribute_context();
    const proton::IDocumentMetaStore& meta_store();
};

MatchingTestSharedState::MatchingTestSharedState() : _thread_bundle(), _attribute_context(), _meta_store() {
}

MatchingTestSharedState::~MatchingTestSharedState() = default;

vespalib::ThreadBundle& MatchingTestSharedState::thread_bundle() {
    if (!_thread_bundle) {
        _thread_bundle = std::make_unique<vespalib::SimpleThreadBundle>(max_threads);
    }
    return *_thread_bundle;
}

IAttributeContext& MatchingTestSharedState::attribute_context() {
    if (!_attribute_context) {
        _attribute_context = std::make_unique<MockAttributeContext>();
        // attribute context
        {
            auto                   attr = std::make_shared<SingleInt32ExtAttribute>("a1");
            AttributeVector::DocId docid(0);
            for (uint32_t i = 0; i < NUM_DOCS; ++i) {
                attr->addDoc(docid);
                attr->add(i, docid); // value = docid
            }
            CHECK(docid + 1 == NUM_DOCS);
            _attribute_context->add(attr);
        }
        {
            auto                   attr = std::make_shared<SingleInt32ExtAttribute>("a2");
            AttributeVector::DocId docid(0);
            for (uint32_t i = 0; i < NUM_DOCS; ++i) {
                attr->addDoc(docid);
                attr->add(i * 2, docid); // value = docid * 2
            }
            CHECK(docid + 1 == NUM_DOCS);
            _attribute_context->add(attr);
        }
        {
            auto                   attr = std::make_shared<SingleInt32ExtAttribute>("a3");
            AttributeVector::DocId docid(0);
            for (uint32_t i = 0; i < NUM_DOCS; ++i) {
                attr->addDoc(docid);
                attr->add(i % 10, docid);
            }
            CHECK(docid + 1 == NUM_DOCS);
            _attribute_context->add(attr);
        }
    }
    return *_attribute_context;
}

const proton::IDocumentMetaStore& MatchingTestSharedState::meta_store() {
    if (!_meta_store) {
        _meta_store = std::make_unique<DocumentMetaStore>(std::make_shared<bucketdb::BucketDBOwner>());
        // metaStore
        for (uint32_t i = 0; i < NUM_DOCS; ++i) {
            document::DocumentId docId(std::format("id:ns:searchdocument::{}", i));
            document::BucketId   bucketId(BucketFactory::getBucketId(docId));
            uint32_t             docSize = 1;
            _meta_store->put(docId, bucketId, Timestamp(0u), docSize, i, 0u);
            _meta_store->setBucketState(bucketId, true);
        }
    }
    return *_meta_store;
}

vespalib::ThreadBundle& ttb() {
    return vespalib::ThreadBundle::trivial();
}

void inject_match_phase_limiting(Properties& setup, const std::string& attribute, size_t max_hits, bool descending) {
    Properties cfg;
    cfg.add(indexproperties::matchphase::DegradationAttribute::NAME, attribute);
    cfg.add(indexproperties::matchphase::DegradationAscendingOrder::NAME, descending ? "false" : "true");
    cfg.add(indexproperties::matchphase::DegradationMaxHits::NAME, std::format("{}", max_hits));
    setup.import(cfg);
}

FakeResult make_elem_result(const std::vector<std::pair<uint32_t, std::vector<uint32_t>>>& match_data) {
    FakeResult result;
    uint32_t   pos_should_be_ignored = 0;
    for (const auto& doc : match_data) {
        result.doc(doc.first);
        for (const auto& elem : doc.second) {
            result.elem(elem).pos(++pos_should_be_ignored);
        }
    }
    return result;
}

std::string make_simple_stack_dump(const std::string& field, const std::string& term) {
    QueryBuilder<ProtonNodeTypes> builder;
    builder.addStringTerm(term, field, 1, search::query::Weight(1));
    return StackDumpCreator::create(*builder.build());
}

std::string make_same_element_stack_dump(const std::string& view, const std::string& field1, const std::string& term1,
                                         const std::string& field2, const std::string& term2,
                                         int32_t same_element_id = 0) {
    QueryBuilder<ProtonNodeTypes> builder;
    builder.addSameElement(2, view, same_element_id, Weight(1));
    builder.addStringTerm(term1, field1, 1, Weight(1));
    builder.addStringTerm(term2, field2, 2, Weight(1));
    return StackDumpCreator::create(*builder.build());
}

std::string make_same_element_stack_dump(const std::string& a1_term, const std::string& f1_term) {
    return make_same_element_stack_dump("my", "a1", a1_term, "f1", f1_term);
}

// sameElement over the virtual field 'ix', which only has struct field indexes (no struct field attributes).
std::string make_index_only_same_element_stack_dump(const std::string& f1_term, const std::string& f2_term) {
    return make_same_element_stack_dump("ix", "f1", f1_term, "f2", f2_term);
}

std::string make_equiv_stack_dump(const std::string& field1, const std::string& term1, const std::string& field2,
                                  const std::string& term2) {
    QueryBuilder<ProtonNodeTypes> builder;
    builder.addEquiv(2, 1, Weight(1));
    builder.addStringTerm(term1, field1, 2, Weight(1));
    builder.addStringTerm(term2, field2, 3, Weight(1));
    return StackDumpCreator::create(*builder.build());
}

// sameElement(ix.f1:f1_term, ix.f2:f2_term) OR ix.f1:single_term
std::string make_index_only_same_element_or_term_stack_dump(const std::string& f1_term, const std::string& f2_term,
                                                            const std::string& single_term) {
    QueryBuilder<ProtonNodeTypes> builder;
    builder.addOr(2);
    builder.addSameElement(2, "ix", 0, Weight(1));
    builder.addStringTerm(f1_term, "f1", 1, Weight(1));
    builder.addStringTerm(f2_term, "f2", 2, Weight(1));
    builder.addStringTerm(single_term, "ix.f1", 3, Weight(1));
    return StackDumpCreator::create(*builder.build());
}

std::string make_two_term_and_stack_dump(const std::string& field, const std::string& term1,
                                         const std::string& term2) {
    QueryBuilder<ProtonNodeTypes> builder;
    builder.addAnd(2);
    builder.addStringTerm(term1, field, 1, Weight(1));
    builder.addStringTerm(term2, field, 2, Weight(1));
    return StackDumpCreator::create(*builder.build());
}

size_t feature_index(const std::vector<std::string>& names, const std::string& name) {
    for (size_t i = 0; i < names.size(); ++i) {
        if (names[i] == name) {
            return i;
        }
    }
    ADD_FAILURE() << "match feature '" << name << "' not found";
    return names.size();
}

struct ProfileTagWalk {
    bool                                                  present = false;
    std::vector<size_t>                                   entries_per_thread; // one element per thread trace
    size_t                                                entries_with_roots = 0;
    std::map<std::string, int64_t>                        root_counts;
    std::map<std::string, std::map<std::string, int64_t>> child_counts;
    ~ProfileTagWalk();
};

ProfileTagWalk::~ProfileTagWalk() = default;

ProfileTagWalk walk_profile_tag(const SearchRequest& req, std::string_view tag) {
    ProfileTagWalk out;
    if (!req.trace().hasTrace()) {
        return out;
    }
    const auto& traces = req.trace().getTraces();
    for (size_t i = 0; i < traces.entries(); ++i) {
        if (traces[i]["tag"].asString().make_string() != "query_execution") {
            continue;
        }
        const auto& threads = traces[i]["threads"];
        for (size_t t = 0; t < threads.entries(); ++t) {
            const auto& ttraces = threads[t]["traces"];
            out.entries_per_thread.push_back(0);
            for (size_t j = 0; j < ttraces.entries(); ++j) {
                if (ttraces[j]["tag"].asString().make_string() != tag) {
                    continue;
                }
                out.present = true;
                ++out.entries_per_thread.back();
                const auto& roots = ttraces[j]["roots"];
                if (roots.entries() > 0) {
                    ++out.entries_with_roots;
                }
                for (size_t r = 0; r < roots.entries(); ++r) {
                    const std::string name = roots[r]["name"].asString().make_string();
                    out.root_counts[name] += roots[r]["count"].asLong();
                    const auto& children = roots[r]["children"];
                    for (size_t c = 0; c < children.entries(); ++c) {
                        out.child_counts[name][children[c]["name"].asString().make_string()] +=
                            children[c]["count"].asLong();
                    }
                }
            }
        }
    }
    return out;
}

// Turns on tracing; the caller sets the profile depths on the returned trace.
search::engine::Trace& enable_tracing(SearchRequest& req) {
    req.setTraceLevel(1, 1);
    return req.trace();
}

// Three labeled query items: a term in f1, a term in f2 and a label wrapper
// (which searches no field of its own) around a term in f1.
std::string make_labeled_terms_and_wrapper_stack_dump(double wrapper_score = 1.0) {
    QueryBuilder<ProtonNodeTypes> builder;
    builder.addAnd(3);
    builder.addStringTerm("foo", "f1", 1, Weight(1));
    builder.addStringTerm("baz", "f2", 2, Weight(1));
    builder.add_label_wrapper(3, wrapper_score);
    builder.addStringTerm("bar", "f1", 4, Weight(1));
    return StackDumpCreator::create(*builder.build());
}

// A labeled in on f1 (alternatives foo and bar) or'ed with a labeled term in f2,
// so that a document can hit without matching the in. Serialized as protobuf,
// since the stack dump creator does not write the unique id of multi-term items.
SerializedQueryTreeSP make_labeled_in_or_term_query() {
    QueryBuilder<ProtonNodeTypes> builder;
    builder.addOr(2);
    auto alternatives = std::make_unique<StringTermVector>(2);
    alternatives->addTerm("foo");
    alternatives->addTerm("bar");
    builder.add_in_term(std::move(alternatives), MultiTerm::Type::STRING, "f1", 1, Weight(1));
    builder.addStringTerm("baz", "f2", 2, Weight(1));
    QueryToProtobuf converter;
    auto            proto_query_tree = converter.serialize(*builder.build());
    return SerializedQueryTree::fromProtobuf(std::make_unique<decltype(proto_query_tree)>(proto_query_tree));
}

std::string make_near_stack_dump(bool ordered, const std::string& term1, const std::string& term2,
                                 const std::string& field = "f3") {
    QueryBuilder<ProtonNodeTypes> builder;
    constexpr int                 child_count = 2;
    constexpr size_t              distance = 10;
    constexpr size_t              num_negative_children = 0;
    constexpr size_t              exclusion_distance = 0;
    if (ordered) {
        builder.addONear(child_count, distance, num_negative_children, exclusion_distance);
    } else {
        builder.addNear(child_count, distance, num_negative_children, exclusion_distance);
    }
    builder.addStringTerm(term1, field, 1, Weight(1));
    builder.addStringTerm(term2, field, 2, Weight(1));
    return StackDumpCreator::create(*builder.build());
}

//-----------------------------------------------------------------------------

struct EmptyRankingAssetsRepo : public search::fef::IRankingAssetsRepo {
    vespalib::eval::ConstantValue::UP getConstant(const std::string&) const override { return {}; }

    std::string getExpression(const std::string&) const override { return {}; }

    const OnnxModel* getOnnxModel(const std::string&) const override { return nullptr; }
};

//-----------------------------------------------------------------------------

struct MyWorld {
    MatchingTestSharedState&          shared_state;
    Schema                            schema;
    Properties                        config;
    FakeSearchContext                 searchContext;
    IAttributeContext&                attributeContext;
    std::shared_ptr<SessionManager>   sessionManager;
    const proton::IDocumentMetaStore& metaStore;
    MatchingStats                     matchingStats;
    vespalib::TestClock               clock;
    QueryLimiter                      queryLimiter;
    PostingListPrefetchSettings       prefetch_settings;
    EmptyRankingAssetsRepo            constantValueRepo;

    MyWorld(MatchingTestSharedState& shared_state);
    ~MyWorld();

    void basicSetup(size_t heapSize = 10, size_t arraySize = 100) {
        // schema
        schema.addIndexField(Schema::IndexField("f1", DataType::STRING));
        schema.addIndexField(Schema::IndexField("f2", DataType::STRING));
        schema.addIndexField(Schema::IndexField("f3", DataType::STRING, schema::CollectionType::ARRAY));
        schema.addIndexField(Schema::IndexField("tensor_field", DataType::TENSOR));
        schema.addIndexField(Schema::IndexField("my.f1", DataType::STRING));
        schema.addAttributeField(Schema::AttributeField("a1", DataType::INT32));
        schema.addAttributeField(Schema::AttributeField("a2", DataType::INT32));
        schema.addAttributeField(Schema::AttributeField("a3", DataType::INT32));
        schema.addAttributeField(Schema::AttributeField("predicate_field", DataType::BOOLEANTREE));
        schema.addAttributeField(Schema::AttributeField("my.a1", DataType::STRING));

        // config
        config.add(indexproperties::rank::FirstPhase::NAME, "attribute(a1)");
        config.add(indexproperties::hitcollector::HeapSize::NAME, (vespalib::asciistream() << heapSize).view());
        config.add(indexproperties::hitcollector::ArraySize::NAME, (vespalib::asciistream() << arraySize).view());
        config.add(indexproperties::summary::Feature::NAME, "matches(f1)");
        config.add(indexproperties::summary::Feature::NAME, "rankingExpression(\"reduce(tensor(x[3])(x),sum)\")");
        config.add(indexproperties::summary::Feature::NAME, "rankingExpression(\"tensor(x[3])(x)\")");
        config.add(indexproperties::summary::Feature::NAME, "value(100)");
        config.add(indexproperties::summary::Feature::NAME, " attribute ( a1 ) "); // will be sorted and normalized

        config.add(indexproperties::dump::IgnoreDefaultFeatures::NAME, "true");
        config.add(indexproperties::dump::Feature::NAME, "attribute(a2)");

        // search context
        searchContext.setLimit(NUM_DOCS);
        searchContext.addIdx(0).addIdx(1);
        for (uint32_t i = 0; i < NUM_DOCS; ++i) {
            searchContext.selector().setSource(i, i % 2); // even -> 0
                                                          // odd  -> 1
        }

        // grouping
        sessionManager = std::make_shared<SessionManager>(100);
    }

    void setup_sort_feature_by_a1() {
        config.add(indexproperties::sort::Feature::NAME, "attribute(a1)");
        config.add(indexproperties::feature_rename::Rename::NAME, "attribute(a1)");
        config.add(indexproperties::feature_rename::Rename::NAME, "by_a1");
    }

    void setup_sort_feature_bm25() {
        config.add(indexproperties::sort::Feature::NAME, "bm25(f1)");
        config.add(indexproperties::feature_rename::Rename::NAME, "bm25(f1)");
        config.add(indexproperties::feature_rename::Rename::NAME, "title_bm25");
        // FakeIndexSearchable reports average field length 0. Override it so the
        // synthetic BM25 scores are finite and exercise feature ordering.
        config.add("bm25(f1).averageFieldLength", "10");
    }

    void setup_sort_feature_expr(const std::string& public_name, const std::string& script) {
        const std::string backend = "rankingExpression(" + public_name + ")";
        config.add(indexproperties::sort::Feature::NAME, backend);
        config.add(backend + ".rankingScript", script);
        config.add(indexproperties::feature_rename::Rename::NAME, backend);
        config.add(indexproperties::feature_rename::Rename::NAME, public_name);
    }

    void set_property(const std::string& name, const std::string& value) {
        Properties cfg;
        cfg.add(name, value);
        config.import(cfg);
    }

    void setup_match_features() {
        config.add(indexproperties::match::Feature::NAME, "attribute(a1)");
        config.add(indexproperties::match::Feature::NAME, "attribute(a2)");
        config.add(indexproperties::match::Feature::NAME, "matches(a1)");
        config.add(indexproperties::match::Feature::NAME, "matches(f1)");
        config.add(indexproperties::match::Feature::NAME, "rankingExpression(\"tensor(x[3])(x)\")");
    }

    void setup_num_docs_indexed_match_feature() {
        config.add(indexproperties::match::Feature::NAME, "num_docs_indexed");
    }

    void setup_query_term_document_frequency_match_features() {
        config.add(indexproperties::match::Feature::NAME, "queryTermDocumentFrequency(f1)");
        config.add(indexproperties::match::Feature::NAME,
                   "rankingExpression(\"queryTermDocumentFrequency(f1){term:0}\")");
        config.add(indexproperties::match::Feature::NAME,
                   "rankingExpression(\"reduce(merge(queryTermDocumentFrequency(f1),"
                   "queryTermDocumentFrequency(f2),f(a,b)(max(a,b))),sum,term)\")");
    }

    void setup_bm25_label_match_features() {
        config.add(indexproperties::match::Feature::NAME, "bm25(f1)");
        config.add(indexproperties::match::Feature::NAME, "bm25(\"field:f1\",\"label:t1\")");
        config.add(indexproperties::match::Feature::NAME, "bm25(f1,\"label:t2\")");
        config.add(indexproperties::match::Feature::NAME, "bm25_for_labels(f1)");
        config.add(indexproperties::match::Feature::NAME, "rankingExpression(\"bm25_for_labels(f1){label:t1}\")");
    }

    void setup_matches_for_labels_match_features() {
        config.add(indexproperties::match::Feature::NAME, "matches_for_labels(f1)");
        config.add(indexproperties::match::Feature::NAME, "rankingExpression(\"matches_for_labels(f1){label:t1}\")");
    }

    void setup_matches_for_labels_any_field_match_features() {
        config.add(indexproperties::match::Feature::NAME, "matches_for_labels");
        config.add(indexproperties::match::Feature::NAME, "matches_for_labels(f1)");
        config.add(indexproperties::match::Feature::NAME, "rankingExpression(\"matches_for_labels{label:t3}\")");
        config.add(indexproperties::match::Feature::NAME, "itemRawScore(t3)");
    }

    void setup_feature_renames() {
        config.add(indexproperties::feature_rename::Rename::NAME, "matches(f1)");
        config.add(indexproperties::feature_rename::Rename::NAME, "foobar");
        config.add(indexproperties::feature_rename::Rename::NAME, "rankingExpression(\"tensor(x[3])(x)\")");
        config.add(indexproperties::feature_rename::Rename::NAME, "tensor(x[3])(x)");
    }

    static void verify_match_features(SearchReply& reply, const std::string& matched_field) {
        if (reply.hits.empty()) {
            EXPECT_EQ(reply.match_features.names.size(), 0u);
            EXPECT_EQ(reply.match_features.values.size(), 0u);
        } else {
            ASSERT_EQ(reply.match_features.names.size(), 5u);
            EXPECT_EQ(reply.match_features.names[0], "attribute(a1)");
            EXPECT_EQ(reply.match_features.names[1], "attribute(a2)");
            EXPECT_EQ(reply.match_features.names[2], "matches(a1)");
            EXPECT_EQ(reply.match_features.names[3], "matches(f1)");
            EXPECT_EQ(reply.match_features.names[4], "rankingExpression(\"tensor(x[3])(x)\")");
            ASSERT_EQ(reply.match_features.values.size(), 5 * reply.hits.size());
            for (size_t i = 0; i < reply.hits.size(); ++i) {
                const auto* f = &reply.match_features.values[i * 5];
                EXPECT_GT(f[0].as_double(), 0.0);
                EXPECT_GT(f[1].as_double(), 0.0);
                EXPECT_EQ(f[0].as_double(), reply.hits[i].metric);
                EXPECT_EQ(f[0].as_double() * 2, f[1].as_double());
                EXPECT_EQ(f[2].as_double(), double(matched_field == "a1"));
                EXPECT_EQ(f[3].as_double(), double(matched_field == "f1"));
                EXPECT_TRUE(f[4].is_data());
                {
                    nbostream buf(f[4].as_data().data, f[4].as_data().size);
                    auto      actual = spec_from_value(*SimpleValue::from_stream(buf));
                    auto expect = TensorSpec("tensor(x[3])").add({{"x", 0}}, 0).add({{"x", 1}}, 1).add({{"x", 2}}, 2);
                    EXPECT_EQ(actual, expect);
                }
            }
        }
    }

    static void verify_match_feature_renames(SearchReply& reply, const std::string& matched_field) {
        if (reply.hits.empty()) {
            EXPECT_EQ(reply.match_features.names.size(), 0u);
            EXPECT_EQ(reply.match_features.values.size(), 0u);
        } else {
            ASSERT_EQ(reply.match_features.names.size(), 5u);
            EXPECT_EQ(reply.match_features.names[3], "foobar");
            EXPECT_EQ(reply.match_features.names[4], "tensor(x[3])(x)");
            ASSERT_EQ(reply.match_features.values.size(), 5 * reply.hits.size());
            for (size_t i = 0; i < reply.hits.size(); ++i) {
                const auto* f = &reply.match_features.values[i * 5];
                EXPECT_EQ(f[3].as_double(), double(matched_field == "f1"));
                EXPECT_TRUE(f[4].is_data());
            }
        }
    }

    static void verify_num_docs_indexed_match_feature(SearchReply& reply) {
        ASSERT_GT(reply.hits.size(), 0u);
        ASSERT_EQ(reply.match_features.names.size(), 1u);
        EXPECT_EQ(reply.match_features.names[0], "num_docs_indexed");
        ASSERT_EQ(reply.match_features.values.size(), reply.hits.size());
        for (const auto& value : reply.match_features.values) {
            EXPECT_EQ(value.as_double(), NUM_DOCS - 1);
        }
    }

    static void verify_query_term_document_frequency_match_features(SearchReply& reply) {
        ASSERT_GT(reply.hits.size(), 0u);
        ASSERT_EQ(reply.match_features.names.size(), 3u);
        EXPECT_EQ(reply.match_features.names[0], "queryTermDocumentFrequency(f1)");
        EXPECT_EQ(reply.match_features.names[1], "rankingExpression(\"queryTermDocumentFrequency(f1){term:0}\")");
        EXPECT_EQ(reply.match_features.names[2], "rankingExpression(\"reduce(merge(queryTermDocumentFrequency(f1),"
                                                 "queryTermDocumentFrequency(f2),f(a,b)(max(a,b))),sum,term)\")");
        ASSERT_EQ(reply.match_features.values.size(), 3 * reply.hits.size());
        // the term "spread" matches 9 documents in f1 (see basicResults())
        auto expect = TensorSpec("tensor<float>(term{})").add({{"term", "0"}}, 9);
        for (size_t i = 0; i < reply.hits.size(); ++i) {
            const auto* f = &reply.match_features.values[i * 3];
            ASSERT_TRUE(f[0].is_data());
            {
                nbostream buf(f[0].as_data().data, f[0].as_data().size);
                EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
            }
            EXPECT_EQ(f[1].as_double(), 9.0);
            // the term does not search f2, so the merge keeps the f1 cell
            EXPECT_EQ(f[2].as_double(), 9.0);
        }
    }

    void setup_match_phase_limiting(const std::string& attribute, size_t max_hits, bool descending) {
        inject_match_phase_limiting(config, attribute, max_hits, descending);
    }

    void add_match_phase_limiting_result(const std::string& attribute, size_t want_docs, bool descending,
                                         std::initializer_list<uint32_t> docs) {
        auto       term = std::format("[;;{}{}]", descending ? "-" : "", want_docs);
        FakeResult result;
        for (uint32_t doc : docs) {
            result.doc(doc);
        }
        searchContext.attr().addResult(attribute, term, result);
    }

    void setupSecondPhaseRanking() {
        Properties cfg;
        cfg.add(indexproperties::rank::SecondPhase::NAME, "attribute(a2)");
        cfg.add(indexproperties::hitcollector::HeapSize::NAME, "3");
        config.import(cfg);
    }

    void verbose_a1_result(const std::string& term) {
        FakeResult result;
        for (uint32_t i = 15; i < NUM_DOCS; ++i) {
            result.doc(i);
        }
        searchContext.attr().addResult("a1", term, result);
    }

    void add_same_element_results(const std::string& my_a1_term, const std::string& my_f1_0_term) {
        auto my_a1_result = make_elem_result({{10, {1}}, {20, {2, 3}}, {21, {2}}});
        auto my_f1_0_result = make_elem_result({{10, {2}}, {20, {1, 2}}, {21, {2}}});
        searchContext.attr().addResult("my.a1", my_a1_term, my_a1_result);
        searchContext.idx(0).getFake().addResult("my.f1", my_f1_0_term, my_f1_0_result);
    }

    // Struct field indexes 'ix.f1' and 'ix.f2' (e.g. from an array of struct field 'ix'), without any struct field
    // attributes, so the virtual field 'ix' is made from indexes only.
    void add_index_only_struct_fields() {
        schema.addIndexField(Schema::IndexField("ix.f1", DataType::STRING, schema::CollectionType::ARRAY));
        schema.addIndexField(Schema::IndexField("ix.f2", DataType::STRING, schema::CollectionType::ARRAY));
    }

    // doc 10: ix.f1 and ix.f2 match in different elements, so no same element match.
    // doc 20: ix.f1 matches elements {0,2} and ix.f2 matches element {2}; only element 2 matches both.
    void add_index_only_same_element_results(const std::string& f1_term, const std::string& f2_term) {
        auto f1_result = make_elem_result({{10, {1}}, {20, {0, 2}}});
        auto f2_result = make_elem_result({{10, {0}}, {20, {2}}});
        searchContext.idx(0).getFake().addResult("ix.f1", f1_term, f1_result);
        searchContext.idx(0).getFake().addResult("ix.f2", f2_term, f2_result);
    }

    // doc 10: ix.f1 matches elements {1}, ix.f2 matches elements {0, 3}.
    // doc 20: ix.f1 matches elements {0, 2}, ix.f2 matches element {2}.
    void add_index_only_single_term_results(const std::string& term) {
        searchContext.idx(0).getFake().addResult("ix.f1", term, make_elem_result({{10, {1}}, {20, {0, 2}}}));
        searchContext.idx(0).getFake().addResult("ix.f2", term, make_elem_result({{10, {0, 3}}, {20, {2}}}));
    }

    // Map of struct field 'mm' (map<string, struct{name, title}>) with indexes on the key and a nested struct field.
    void add_index_only_map_of_struct_fields() {
        schema.addIndexField(Schema::IndexField("mm.key", DataType::STRING, schema::CollectionType::ARRAY));
        schema.addIndexField(Schema::IndexField("mm.value.name", DataType::STRING, schema::CollectionType::ARRAY));
    }

    // doc 10: mm.key matches element {0}, mm.value.name matches elements {2}.
    // doc 20: mm.key matches no element, mm.value.name matches elements {1, 3}.
    void add_index_only_map_of_struct_results(const std::string& term) {
        searchContext.idx(0).getFake().addResult("mm.key", term, make_elem_result({{10, {0}}}));
        searchContext.idx(0).getFake().addResult("mm.value.name", term, make_elem_result({{10, {2}}, {20, {1, 3}}}));
    }

    // Fieldset 'ix_all' over the struct field indexes 'ix.f1' and 'ix.f2'.
    void add_index_only_fieldset() {
        Schema::FieldSet ix_all("ix_all");
        ix_all.addField("ix.f1").addField("ix.f2");
        schema.addFieldSet(ix_all);
    }

    // doc 10: A near B in element 1 of 'ix.f1' and in element 3 of 'ix.f2'.
    void add_index_only_near_result_in_both_struct_fields() {
        auto ix_f1_field = get_field_info("ix.f1")->id();
        auto ix_f2_field = get_field_info("ix.f2")->id();
        auto docs = FakeIndex()
                        .doc(10)
                        .field(ix_f1_field)
                        .elem(0, "A")
                        .elem(1, "AB")
                        .elem(2, "B")
                        .field(ix_f2_field)
                        .elem(0, "A")
                        .elem(2, "B")
                        .elem(3, "BA");
        for (char term : {'A', 'B'}) {
            searchContext.idx(0).getFake().addResult("ix.f1", std::string(1, term), docs.lookup(term, ix_f1_field));
            searchContext.idx(0).getFake().addResult("ix.f2", std::string(1, term), docs.lookup(term, ix_f2_field));
        }
    }

    // Same positions as add_near_result(), but in the struct field index 'ix.f1'.
    void add_index_only_near_result() {
        auto ix_f1_field = get_field_info("ix.f1")->id();
        auto docs = FakeIndex()
                        .field(ix_f1_field)
                        .doc(10)
                        .elem(1, ".ABC")
                        .elem(2, "AC")
                        .elem(3, "BAC")
                        .elem(4, "CA")
                        .elem(5, "BCB")
                        .elem(6, "AC");
        searchContext.idx(0).getFake().addResult("ix.f1", "A", docs.lookup('A', ix_f1_field));
        searchContext.idx(0).getFake().addResult("ix.f1", "B", docs.lookup('B', ix_f1_field));
    }

    void add_near_result() {
        auto f3_field = get_field_info("f3")->id();
        auto docs = FakeIndex()
                        .field(f3_field)
                        .doc(10)
                        .elem(1, ".ABC")
                        .elem(2, "AC")
                        .elem(3, "BAC")
                        .elem(4, "CA")
                        .elem(5, "BCB")
                        .elem(6, "AC");
        searchContext.idx(0).getFake().addResult("f3", "A", docs.lookup('A', f3_field));
        searchContext.idx(0).getFake().addResult("f3", "B", docs.lookup('B', f3_field));
    }

    void basicResults() {
        searchContext.idx(0).getFake().addResult("f1", "foo", FakeResult().doc(10).doc(20).doc(30));
        searchContext.idx(0).getFake().addResult(
            "f1", "spread",
            FakeResult().doc(100).doc(200).doc(300).doc(400).doc(500).doc(600).doc(700).doc(800).doc(900));
    }

    static void setStackDump(Request& request, const std::string& stack_dump) {
        request.setSerializedQueryTree(SerializedQueryTree::fromStackDump(stack_dump));
    }

    static SearchRequest::SP createRequest(SerializedQueryTreeSP query_tree) {
        SearchRequest::SP request(new SearchRequest);
        request->setTimeout(60s);
        request->setSerializedQueryTree(std::move(query_tree));
        request->maxhits = 10;
        return request;
    }

    static SearchRequest::SP createRequest(const std::string& stack_dump) {
        return createRequest(SerializedQueryTree::fromStackDump(stack_dump));
    }

    static SearchRequest::SP createSimpleRequest(const std::string& field, const std::string& term) {
        return createRequest(make_simple_stack_dump(field, term));
    }

    static SearchRequest::SP createSameElementRequest(const std::string& a1_term, const std::string& f1_term) {
        return createRequest(make_same_element_stack_dump(a1_term, f1_term));
    }

    Matcher::SP createMatcher() {
        return std::make_shared<Matcher>(schema, config, clock.nowRef(), queryLimiter, prefetch_settings,
                                         constantValueRepo, 0);
    }

    struct MySearchHandler : ISearchHandler {
        Matcher::SP _matcher;

        explicit MySearchHandler(Matcher::SP matcher) noexcept : _matcher(std::move(matcher)) {}

        DocsumReply::UP getDocsums(const DocsumRequest&) override { return {}; }
        SearchReply::UP match(const SearchRequest&, vespalib::ThreadBundle&) const override { return {}; }
    };

    void verify_diversity_filter(const SearchRequest& req, bool expectDiverse) {
        Matcher::SP                        matcher = createMatcher();
        search::fef::Properties            overrides;
        search::queryeval::QuerySetupStats setup_stats;
        auto                               mtf =
            matcher->create_match_tools_factory(req, searchContext, attributeContext, metaStore, overrides, ttb(),
                                                nullptr, setup_stats, searchContext.getDocIdLimit(), true);
        auto diversity = mtf->createDiversifier(HeapSize::lookup(config));
        EXPECT_EQ(expectDiverse, static_cast<bool>(diversity));
    }

    double get_first_phase_termwise_limit() {
        Matcher::SP                        matcher = createMatcher();
        SearchRequest::SP                  request = createSimpleRequest("f1", "spread");
        search::fef::Properties            overrides;
        search::queryeval::QuerySetupStats setup_stats;
        auto                               mtf =
            matcher->create_match_tools_factory(*request, searchContext, attributeContext, metaStore, overrides,
                                                ttb(), nullptr, setup_stats, searchContext.getDocIdLimit(), true);
        MatchTools::UP match_tools = mtf->createMatchTools();
        match_tools->setup_first_phase(nullptr);
        return match_tools->match_data().get_termwise_limit();
    }

    bool sort_needs_unpack(const std::vector<std::string>& public_names) {
        Matcher::SP                        matcher = createMatcher();
        SearchRequest::SP                  request = createSimpleRequest("f1", "spread");
        search::fef::Properties            overrides;
        search::queryeval::QuerySetupStats setup_stats;
        auto                               mtf =
            matcher->create_match_tools_factory(*request, searchContext, attributeContext, metaStore, overrides,
                                                ttb(), nullptr, setup_stats, searchContext.getDocIdLimit(), true);
        EXPECT_TRUE(mtf->prepare_and_install_sort_features(public_names));
        MatchTools::UP match_tools = mtf->createMatchTools();
        match_tools->setup_first_phase_and_sort(nullptr, nullptr, false);
        return match_tools->sort_needs_unpack();
    }

    SearchReply::UP performSearch(const SearchRequest& req, size_t threads) {
        Matcher::SP                    matcher = createMatcher();
        SearchSession::OwnershipBundle owned_objects(
            {std::make_unique<MockAttributeContext>(), std::make_unique<FakeSearchContext>()},
            std::make_shared<MySearchHandler>(matcher));
        CHECK(threads <= MatchingTestSharedState::max_threads);
        vespalib::LimitedThreadBundleWrapper threadBundle(shared_state.thread_bundle(), threads);
        SearchReply::UP reply = matcher->match(req, threadBundle, searchContext, attributeContext, *sessionManager,
                                               metaStore, metaStore.getBucketDB(), std::move(owned_objects));
        matchingStats.add(matcher->getStats());
        return reply;
    }

    static DocsumRequest::UP create_docsum_request(const std::string&                    stack_dump,
                                                   const std::initializer_list<uint32_t> docs) {
        auto req = std::make_unique<DocsumRequest>();
        setStackDump(*req, stack_dump);
        for (uint32_t docid : docs) {
            req->hits.emplace_back();
            req->hits.back().docid = docid;
        }
        return req;
    }

    static DocsumRequest::SP createSimpleDocsumRequest(const std::string& field, const std::string& term) {
        // match a subset of basic result + request for a non-hit (not
        // sorted on docid)
        return create_docsum_request(make_simple_stack_dump(field, term), {30, 10, 15});
    }

    std::unique_ptr<FieldInfo> get_field_info(const std::string& field_name) {
        Matcher::SP      matcher = createMatcher();
        const FieldInfo* field = matcher->get_index_env().getFieldByName(field_name);
        if (field == nullptr) {
            return {};
        }
        return std::make_unique<FieldInfo>(*field);
    }

    FeatureSet::SP getSummaryFeatures(const DocsumRequest& req) {
        Matcher::SP matcher = createMatcher();
        auto docsum_matcher = matcher->create_docsum_matcher(req, searchContext, attributeContext, *sessionManager);
        return docsum_matcher->get_summary_features();
    }

    FeatureSet::SP getRankFeatures(const DocsumRequest& req) {
        Matcher::SP matcher = createMatcher();
        auto docsum_matcher = matcher->create_docsum_matcher(req, searchContext, attributeContext, *sessionManager);
        return docsum_matcher->get_rank_features();
    }

    MatchingElements::UP get_matching_elements(const DocsumRequest& req, const MatchingElementsFields& fields) {
        Matcher::SP matcher = createMatcher();
        auto docsum_matcher = matcher->create_docsum_matcher(req, searchContext, attributeContext, *sessionManager);
        return docsum_matcher->get_matching_elements(fields);
    }
};

MyWorld::MyWorld(MatchingTestSharedState& shared_state_in)
    : shared_state(shared_state_in),
      schema(),
      config(),
      searchContext(),
      attributeContext(shared_state.attribute_context()),
      sessionManager(),
      metaStore(shared_state.meta_store()),
      matchingStats(),
      clock(),
      queryLimiter(),
      prefetch_settings() {
}
MyWorld::~MyWorld() = default;
//-----------------------------------------------------------------------------
//-----------------------------------------------------------------------------

void verifyViewResolver(const ViewResolver& resolver) {
    {
        std::vector<std::string> fields;
        EXPECT_TRUE(resolver.resolve("foo", fields));
        ASSERT_TRUE(fields.size() == 2u);
        EXPECT_EQ("x", fields[0]);
        EXPECT_EQ("y", fields[1]);
    }
    {
        std::vector<std::string> fields;
        EXPECT_TRUE(resolver.resolve("bar", fields));
        ASSERT_TRUE(fields.size() == 1u);
        EXPECT_EQ("z", fields[0]);
    }
    {
        std::vector<std::string> fields;
        EXPECT_TRUE(!resolver.resolve("baz", fields));
        ASSERT_TRUE(fields.size() == 1u);
        EXPECT_EQ("baz", fields[0]);
    }
}

class MatchingTest : public ::testing::Test {
    static std::unique_ptr<MatchingTestSharedState> _shared_state;

protected:
    MatchingTest();
    ~MatchingTest() override;
    static void SetUpTestSuite();
    static void TearDownTestSuite();
    static MatchingTestSharedState& shared_state();
    void assert_near_elements(bool ordered, search::fef::ElementGap element_gap,
                              std::vector<uint32_t> expected_elements);
    void assert_near_on_struct_field_index(bool ordered, std::vector<uint32_t> expected_elements);
};

MatchingTest::MatchingTest() = default;

MatchingTest::~MatchingTest() = default;

void MatchingTest::SetUpTestSuite() {
    _shared_state = std::make_unique<MatchingTestSharedState>();
}

void MatchingTest::TearDownTestSuite() {
    _shared_state.reset();
}

MatchingTestSharedState& MatchingTest::shared_state() {
    return *_shared_state;
}

void MatchingTest::assert_near_elements(bool ordered, search::fef::ElementGap element_gap,
                                        std::vector<uint32_t> expected_elements) {
    (void)element_gap;
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_near_result();
    if (element_gap.has_value()) {
        using ElementGapSetter = search::fef::indexproperties::matching::ElementGap;
        ElementGapSetter::set_for_field(world.config, "f3", std::to_string(element_gap.value()));
    }
    MatchingElementsFields fields;
    fields.add_field("f3");
    auto        request = MyWorld::create_docsum_request(make_near_stack_dump(ordered, "A", "B"), {10});
    auto        result = world.get_matching_elements(*request, fields);
    const auto& list = result->get_matching_elements(10, "f3");
    EXPECT_EQ(expected_elements, list);
}

namespace {

// What matched-elements-only on the summary field 'ix' gives (see StructFieldsMapper and SummaryElementsSelector):
// the field 'ix' itself, and each struct field (attribute or index) mapped to it.
MatchingElementsFields make_ix_fields() {
    MatchingElementsFields fields;
    fields.add_mapping("ix", "ix.f1");
    fields.add_mapping("ix", "ix.f2");
    return fields;
}

// What matched-elements-only on the summary field 'mm' gives: the nested struct field index 'mm.value.name' is mapped
// to the outermost field 'mm', as is 'mm.key'.
MatchingElementsFields make_mm_fields() {
    MatchingElementsFields fields;
    fields.add_mapping("mm", "mm.key");
    fields.add_mapping("mm", "mm.value.name");
    return fields;
}

} // namespace

void MatchingTest::assert_near_on_struct_field_index(bool ordered, std::vector<uint32_t> expected_elements) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_struct_fields();
    world.add_index_only_near_result();
    auto request = MyWorld::create_docsum_request(make_near_stack_dump(ordered, "A", "B", "ix.f1"), {10});
    auto result = world.get_matching_elements(*request, make_ix_fields());
    EXPECT_EQ(expected_elements, result->get_matching_elements(10, "ix"));
    EXPECT_TRUE(result->get_matching_elements(10, "ix.f1").empty());
}

std::unique_ptr<MatchingTestSharedState> MatchingTest::_shared_state;

TEST_F(MatchingTest, require_that_view_resolver_can_be_set_up_directly) {
    ViewResolver resolver;
    resolver.add("foo", "x").add("foo", "y").add("bar", "z");
    verifyViewResolver(resolver);
}

TEST_F(MatchingTest, require_that_view_resolver_can_be_set_up_from_schema) {
    Schema           schema;
    Schema::FieldSet foo("foo");
    foo.addField("x").addField("y");
    Schema::FieldSet bar("bar");
    bar.addField("z");
    schema.addFieldSet(foo);
    schema.addFieldSet(bar);
    ViewResolver resolver = ViewResolver::createFromSchema(schema);
    verifyViewResolver(resolver);
}

//-----------------------------------------------------------------------------

TEST_F(MatchingTest, require_that_matching_is_performed_with_multi_threaded_matcher) {
    for (size_t threads = 1; threads <= 16; ++threads) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.basicResults();
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        SearchReply::UP   reply = world.performSearch(*request, threads);
        EXPECT_EQ(9u, world.matchingStats.docsMatched());
        EXPECT_EQ(9u, reply->hits.size());
        EXPECT_GT(world.matchingStats.matchTimeAvg(), 0.0000001);
    }
}

TEST_F(MatchingTest, require_that_match_features_are_calculated_with_multi_threaded_matcher) {
    for (size_t threads = 1; threads <= 16; ++threads) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.basicResults();
        world.setup_match_features();
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        SearchReply::UP   reply = world.performSearch(*request, threads);
        EXPECT_GT(reply->hits.size(), 0u);
        MyWorld::verify_match_features(*reply, "f1");
    }
}

TEST_F(MatchingTest, require_that_match_features_can_be_renamed) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    world.setup_match_features();
    world.setup_feature_renames();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    SearchReply::UP   reply = world.performSearch(*request, 1);
    EXPECT_GT(reply->hits.size(), 0u);
    MyWorld::verify_match_feature_renames(*reply, "f1");
}

TEST_F(MatchingTest, require_that_num_docs_indexed_match_feature_uses_bm25_docid_limit_count) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    world.setup_num_docs_indexed_match_feature();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    SearchReply::UP   reply = world.performSearch(*request, 1);
    MyWorld::verify_num_docs_indexed_match_feature(*reply);
}

TEST_F(MatchingTest, require_that_query_term_document_frequency_match_feature_has_per_term_doc_freq) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    world.setup_query_term_document_frequency_match_features();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    SearchReply::UP   reply = world.performSearch(*request, 1);
    MyWorld::verify_query_term_document_frequency_match_features(*reply);
}

TEST_F(MatchingTest, require_that_bm25_label_parameter_restricts_scoring_to_labeled_terms) {
    MyWorld world(shared_state());
    world.basicSetup();
    // two terms matching the same documents in field f1
    world.searchContext.idx(0).getFake().addResult("f1", "foo", FakeResult().doc(10).doc(20).doc(30));
    world.searchContext.idx(0).getFake().addResult("f1", "bar", FakeResult().doc(10).doc(20).doc(30));
    world.setup_bm25_label_match_features();
    SearchRequest::SP request = MyWorld::createRequest(make_two_term_and_stack_dump("f1", "foo", "bar"));
    auto&             rankProperties = request->propertiesMap.lookupCreate(MapNames::RANK);
    rankProperties.add("vespa.label.t1.id", "1");
    rankProperties.add("vespa.label.t2.id", "2");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_GT(reply->hits.size(), 0u);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 5u);
    size_t full_idx = feature_index(names, "bm25(f1)");
    size_t t1_idx = feature_index(names, "bm25(\"field:f1\",\"label:t1\")");
    size_t t2_idx = feature_index(names, "bm25(f1,\"label:t2\")");
    size_t tensor_idx = feature_index(names, "bm25_for_labels(f1)");
    size_t slice_idx = feature_index(names, "rankingExpression(\"bm25_for_labels(f1){label:t1}\")");
    ASSERT_EQ(reply->match_features.values.size(), names.size() * reply->hits.size());
    for (size_t i = 0; i < reply->hits.size(); ++i) {
        const auto* values = &reply->match_features.values[i * names.size()];
        double      full_score = values[full_idx].as_double();
        double      t1_score = values[t1_idx].as_double();
        double      t2_score = values[t2_idx].as_double();
        // each labeled feature scores only its term, and together they cover the unlabeled score
        EXPECT_GT(t1_score, 0.0);
        EXPECT_GT(t2_score, 0.0);
        EXPECT_DOUBLE_EQ(full_score, t1_score + t2_score);
        // the tensor feature has one cell per label, each equal to the scalar labeled feature
        ASSERT_TRUE(values[tensor_idx].is_data());
        {
            nbostream buf(values[tensor_idx].as_data().data, values[tensor_idx].as_data().size);
            // the tensor has float cells, so normalize() rounds the double scalar scores the same way
            TensorSpec expect = TensorSpec("tensor<float>(label{})")
                                    .add({{"label", "t1"}}, t1_score)
                                    .add({{"label", "t2"}}, t2_score)
                                    .normalize();
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
        // and slicing a cell out of it evaluates in the backend
        EXPECT_FLOAT_EQ(values[slice_idx].as_double(), t1_score);
    }
}

TEST_F(MatchingTest, require_that_matches_for_labels_reports_matching_labels_and_slice) {
    MyWorld world(shared_state());
    world.basicSetup();
    // two terms matching the same documents in field f1
    world.searchContext.idx(0).getFake().addResult("f1", "foo", FakeResult().doc(10).doc(20).doc(30));
    world.searchContext.idx(0).getFake().addResult("f1", "bar", FakeResult().doc(10).doc(20).doc(30));
    world.setup_matches_for_labels_match_features();
    SearchRequest::SP request = MyWorld::createRequest(make_two_term_and_stack_dump("f1", "foo", "bar"));
    auto&             rankProperties = request->propertiesMap.lookupCreate(MapNames::RANK);
    rankProperties.add("vespa.label.t1.id", "1");
    rankProperties.add("vespa.label.t2.id", "2");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_GT(reply->hits.size(), 0u);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 2u);
    size_t tensor_idx = feature_index(names, "matches_for_labels(f1)");
    ASSERT_LT(tensor_idx, names.size());
    size_t slice_idx = feature_index(names, "rankingExpression(\"matches_for_labels(f1){label:t1}\")");
    ASSERT_LT(slice_idx, names.size());
    ASSERT_EQ(reply->match_features.values.size(), names.size() * reply->hits.size());
    for (size_t i = 0; i < reply->hits.size(); ++i) {
        const auto* values = &reply->match_features.values[i * names.size()];
        ASSERT_TRUE(values[tensor_idx].is_data());
        {
            nbostream buf(values[tensor_idx].as_data().data, values[tensor_idx].as_data().size);
            // both labeled terms hit; cells are 1, not BM25 scores
            TensorSpec expect =
                TensorSpec("tensor<float>(label{})").add({{"label", "t1"}}, 1).add({{"label", "t2"}}, 1);
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
        // slicing a cell out of it evaluates in the backend
        EXPECT_DOUBLE_EQ(values[slice_idx].as_double(), 1.0);
    }
}

TEST_F(MatchingTest, require_that_matches_for_labels_without_field_parameter_ignores_fields) {
    MyWorld world(shared_state());
    world.basicSetup();
    // one labeled term per field, plus a labeled wrapper around a term in f1
    world.searchContext.idx(0).getFake().addResult("f1", "foo", FakeResult().doc(10).doc(20).doc(30));
    world.searchContext.idx(0).getFake().addResult("f2", "baz", FakeResult().doc(10).doc(20).doc(30));
    world.searchContext.idx(0).getFake().addResult("f1", "bar", FakeResult().doc(10).doc(20).doc(30));
    world.setup_matches_for_labels_any_field_match_features();
    SearchRequest::SP request = MyWorld::createRequest(make_labeled_terms_and_wrapper_stack_dump());
    auto&             rankProperties = request->propertiesMap.lookupCreate(MapNames::RANK);
    rankProperties.add("vespa.label.t1.id", "1");
    rankProperties.add("vespa.label.t2.id", "2");
    rankProperties.add("vespa.label.t3.id", "3");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_GT(reply->hits.size(), 0u);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 4u);
    size_t any_field_idx = feature_index(names, "matches_for_labels");
    ASSERT_LT(any_field_idx, names.size());
    size_t f1_idx = feature_index(names, "matches_for_labels(f1)");
    ASSERT_LT(f1_idx, names.size());
    size_t slice_idx = feature_index(names, "rankingExpression(\"matches_for_labels{label:t3}\")");
    ASSERT_LT(slice_idx, names.size());
    size_t wrapper_score_idx = feature_index(names, "itemRawScore(t3)");
    ASSERT_LT(wrapper_score_idx, names.size());
    ASSERT_EQ(reply->match_features.values.size(), names.size() * reply->hits.size());
    for (size_t i = 0; i < reply->hits.size(); ++i) {
        const auto* values = &reply->match_features.values[i * names.size()];
        ASSERT_TRUE(values[any_field_idx].is_data());
        {
            nbostream buf(values[any_field_idx].as_data().data, values[any_field_idx].as_data().size);
            // without a field parameter every label hits, including the wrapper
            // that searches no field at all
            TensorSpec expect = TensorSpec("tensor<float>(label{})")
                                    .add({{"label", "t1"}}, 1)
                                    .add({{"label", "t2"}}, 1)
                                    .add({{"label", "t3"}}, 1);
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
        ASSERT_TRUE(values[f1_idx].is_data());
        {
            nbostream buf(values[f1_idx].as_data().data, values[f1_idx].as_data().size);
            // with a field parameter only the term searching f1 hits; the f2 term
            // and the field-less wrapper are left out
            TensorSpec expect = TensorSpec("tensor<float>(label{})").add({{"label", "t1"}}, 1);
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
        // slicing the wrapper label out of the field-less feature evaluates in the backend
        EXPECT_DOUBLE_EQ(values[slice_idx].as_double(), 1.0);
        // the wrapper is unpacked, so its constant score is available as well
        EXPECT_DOUBLE_EQ(values[wrapper_score_idx].as_double(), 1.0);
    }
}

TEST_F(MatchingTest, require_that_labeled_item_reports_matches_and_wrapper_scores_per_field) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.searchContext.idx(0).getFake().addResult("f1", "foo", FakeResult().doc(10).doc(20).doc(30));
    world.searchContext.idx(0).getFake().addResult("f2", "baz", FakeResult().doc(10).doc(20).doc(30));
    world.searchContext.idx(0).getFake().addResult("f1", "bar", FakeResult().doc(10).doc(20).doc(30));
    world.config.add(indexproperties::match::Feature::NAME, R"(labeled(item,"label:lbl","fields:f"))");
    world.config.add(indexproperties::match::Feature::NAME, R"(labeled(item,"label:lbl","field:f1"))");
    world.config.add(indexproperties::match::Feature::NAME, R"(labeled(item,"label:lbl","field:-"))");
    SearchRequest::SP request = MyWorld::createRequest(make_labeled_terms_and_wrapper_stack_dump(2.5));
    auto&             rankProperties = request->propertiesMap.lookupCreate(MapNames::RANK);
    rankProperties.add("vespa.label.t1.id", "1");
    rankProperties.add("vespa.label.t2.id", "2");
    rankProperties.add("vespa.label.t3.id", "3");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_GT(reply->hits.size(), 0u);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 3u);
    size_t fields_idx = feature_index(names, R"(labeled(item,"label:lbl","fields:f"))");
    ASSERT_LT(fields_idx, names.size());
    size_t f1_idx = feature_index(names, R"(labeled(item,"label:lbl","field:f1"))");
    ASSERT_LT(f1_idx, names.size());
    size_t wrappers_idx = feature_index(names, R"(labeled(item,"label:lbl","field:-"))");
    ASSERT_LT(wrappers_idx, names.size());
    for (size_t i = 0; i < reply->hits.size(); ++i) {
        const auto* values = &reply->match_features.values[i * names.size()];
        ASSERT_TRUE(values[fields_idx].is_data());
        {
            nbostream buf(values[fields_idx].as_data().data, values[fields_idx].as_data().size);
            // plain terms give 1 in their field; the wrapper gives its score in the "-" field
            TensorSpec expect = TensorSpec("tensor<float>(f{},lbl{})")
                                    .add({{"f", "f1"}, {"lbl", "t1"}}, 1)
                                    .add({{"f", "f2"}, {"lbl", "t2"}}, 1)
                                    .add({{"f", "-"}, {"lbl", "t3"}}, 2.5);
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
        ASSERT_TRUE(values[f1_idx].is_data());
        {
            nbostream buf(values[f1_idx].as_data().data, values[f1_idx].as_data().size);
            // with a field only the term searching it counts; the wrapper is skipped
            TensorSpec expect = TensorSpec("tensor<float>(lbl{})").add({{"lbl", "t1"}}, 1);
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
        ASSERT_TRUE(values[wrappers_idx].is_data());
        {
            nbostream buf(values[wrappers_idx].as_data().data, values[wrappers_idx].as_data().size);
            // with field '-' only the wrapper counts
            TensorSpec expect = TensorSpec("tensor<float>(lbl{})").add({{"lbl", "t3"}}, 2.5);
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
    }
}

TEST_F(MatchingTest, require_that_labeled_bm25_scores_labeled_terms_and_splits_labels) {
    MyWorld world(shared_state());
    world.basicSetup();
    // two terms matching the same documents in field f1, with interleaved features
    world.searchContext.idx(0).getFake().addResult(
        "f1", "foo", FakeResult().doc(10).num_occs(2).field_length(20).doc(20).num_occs(1).field_length(5));
    world.searchContext.idx(0).getFake().addResult(
        "f1", "bar", FakeResult().doc(10).num_occs(1).field_length(20).doc(20).num_occs(3).field_length(5));
    world.config.add("bm25(f1).averageFieldLength", "10");
    const std::string t1_name = R"(bm25("field:f1","label:t1"))";
    const std::string t2_name = R"(bm25(f1,"label:t2"))";
    const std::string whole_name = R"(labeled(bm25,"label:lbl","field:f1","celltype:double"))";
    const std::string split_name = R"(labeled(bm25,"label.1:clause","label.2:variant","fields:f"))";
    for (const auto& name : {t1_name, t2_name, whole_name, split_name}) {
        world.config.add(indexproperties::match::Feature::NAME, name);
    }
    SearchRequest::SP request = MyWorld::createRequest(make_two_term_and_stack_dump("f1", "foo", "bar"));
    auto&             rankProperties = request->propertiesMap.lookupCreate(MapNames::RANK);
    // each term has a plain label (used by the scalar reference features) and a label with two parts
    rankProperties.add("vespa.label.t1.id", "1");
    rankProperties.add("vespa.label.t2.id", "2");
    rankProperties.add("vespa.label.c1,v1.id", "1");
    rankProperties.add("vespa.label.c2,v1.id", "2");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(reply->hits.size(), 2u);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 4u);
    size_t t1_idx = feature_index(names, t1_name);
    size_t t2_idx = feature_index(names, t2_name);
    size_t whole_idx = feature_index(names, whole_name);
    size_t split_idx = feature_index(names, split_name);
    ASSERT_LT(std::max({t1_idx, t2_idx, whole_idx, split_idx}), names.size());
    ASSERT_EQ(reply->match_features.values.size(), names.size() * reply->hits.size());
    for (size_t i = 0; i < reply->hits.size(); ++i) {
        const auto* values = &reply->match_features.values[i * names.size()];
        double      t1_score = values[t1_idx].as_double();
        double      t2_score = values[t2_idx].as_double();
        EXPECT_GT(t1_score, 0.0);
        EXPECT_GT(t2_score, 0.0);
        EXPECT_NE(t1_score, t2_score);
        ASSERT_TRUE(values[whole_idx].is_data());
        {
            nbostream buf(values[whole_idx].as_data().data, values[whole_idx].as_data().size);
            // every label gets the bm25 score of its term
            TensorSpec expect = TensorSpec("tensor(lbl{})")
                                    .add({{"lbl", "t1"}}, t1_score)
                                    .add({{"lbl", "t2"}}, t2_score)
                                    .add({{"lbl", "c1,v1"}}, t1_score)
                                    .add({{"lbl", "c2,v1"}}, t2_score);
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
        ASSERT_TRUE(values[split_idx].is_data());
        {
            nbostream buf(values[split_idx].as_data().data, values[split_idx].as_data().size);
            // only the labels with two parts are used; float cells, so normalize() rounds the scores the same way
            TensorSpec expect = TensorSpec("tensor<float>(clause{},f{},variant{})")
                                    .add({{"clause", "c1"}, {"f", "f1"}, {"variant", "v1"}}, t1_score)
                                    .add({{"clause", "c2"}, {"f", "f1"}, {"variant", "v1"}}, t2_score)
                                    .normalize();
            EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        }
    }
}

TEST_F(MatchingTest, require_that_labeled_reports_per_element_for_array_field) {
    MyWorld world(shared_state());
    world.basicSetup();
    // f3 is an array field; the term matches elements 0 and 2 of doc 10, and element 1 of doc 20
    world.searchContext.idx(0).getFake().addResult(
        "f3", "foo",
        FakeResult().doc(10).elem(0).len(4).pos(1).elem(2).len(8).pos(0).pos(3).doc(20).elem(1).len(10).pos(5));
    world.config.add("bm25(f3).averageElementLength", "10");
    const std::string elementwise_name = "elementwise(bm25(f3),e,float)";
    const std::string bm25_name = R"(labeled(bm25,"label:l","elements:e","field:f3"))";
    const std::string item_name = R"(labeled(item,"label:l","elements:e"))";
    for (const auto& name : {elementwise_name, bm25_name, item_name}) {
        world.config.add(indexproperties::match::Feature::NAME, name);
    }
    SearchRequest::SP request = MyWorld::createRequest(make_simple_stack_dump("f3", "foo"));
    request->propertiesMap.lookupCreate(MapNames::RANK).add("vespa.label.t1.id", "1");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(reply->hits.size(), 2u);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 3u);
    size_t elementwise_idx = feature_index(names, elementwise_name);
    size_t bm25_idx = feature_index(names, bm25_name);
    size_t item_idx = feature_index(names, item_name);
    ASSERT_LT(std::max({elementwise_idx, bm25_idx, item_idx}), names.size());
    auto decode = [&](size_t hit, size_t idx) {
        const auto& value = reply->match_features.values[hit * names.size() + idx];
        EXPECT_TRUE(value.is_data());
        nbostream buf(value.as_data().data, value.as_data().size);
        return spec_from_value(*SimpleValue::from_stream(buf));
    };
    size_t total_elements = 0;
    for (size_t i = 0; i < reply->hits.size(); ++i) {
        // the single labeled term is the only term in f3, so the scores are those of elementwise bm25
        TensorSpec elementwise = decode(i, elementwise_idx);
        TensorSpec expect_bm25("tensor<float>(e{},l{})");
        TensorSpec expect_item("tensor<float>(e{},l{})");
        for (const auto& [address, score] : elementwise.cells()) {
            EXPECT_GT(score, 0.0);
            auto labeled_address = address;
            labeled_address.emplace("l", TensorSpec::Label("t1"));
            expect_bm25.add(labeled_address, score);
            expect_item.add(labeled_address, 1.0);
        }
        total_elements += elementwise.cells().size();
        EXPECT_EQ(decode(i, bm25_idx), expect_bm25);
        EXPECT_EQ(decode(i, item_idx), expect_item);
    }
    EXPECT_EQ(total_elements, 3u);
}

TEST_F(MatchingTest, require_that_matches_for_labels_reports_a_labeled_in_term) {
    MyWorld world(shared_state());
    world.basicSetup();
    // the in alternatives match docs 10 and 20; doc 30 only matches the term in f2
    world.searchContext.idx(0).getFake().addResult("f1", "foo", FakeResult().doc(10));
    world.searchContext.idx(0).getFake().addResult("f1", "bar", FakeResult().doc(20));
    world.searchContext.idx(0).getFake().addResult("f2", "baz", FakeResult().doc(30));
    world.setup_matches_for_labels_match_features();
    SearchRequest::SP request = MyWorld::createRequest(make_labeled_in_or_term_query());
    auto&             rankProperties = request->propertiesMap.lookupCreate(MapNames::RANK);
    rankProperties.add("vespa.label.t1.id", "1");
    rankProperties.add("vespa.label.t2.id", "2");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(reply->hits.size(), 3u);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 2u);
    size_t tensor_idx = feature_index(names, "matches_for_labels(f1)");
    ASSERT_LT(tensor_idx, names.size());
    size_t slice_idx = feature_index(names, "rankingExpression(\"matches_for_labels(f1){label:t1}\")");
    ASSERT_LT(slice_idx, names.size());
    ASSERT_EQ(reply->match_features.values.size(), names.size() * reply->hits.size());
    const auto only_f2_hit = document::DocumentId("id:ns:searchdocument::30").getGlobalId();
    for (size_t i = 0; i < reply->hits.size(); ++i) {
        const auto* values = &reply->match_features.values[i * names.size()];
        // the label of the in reaches its term; t2 searches f2, so it is never a cell here
        bool       in_matched = (reply->hits[i].gid != only_f2_hit);
        TensorSpec expect("tensor<float>(label{})");
        if (in_matched) {
            expect.add({{"label", "t1"}}, 1);
        }
        ASSERT_TRUE(values[tensor_idx].is_data());
        nbostream buf(values[tensor_idx].as_data().data, values[tensor_idx].as_data().size);
        EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)), expect);
        EXPECT_DOUBLE_EQ(values[slice_idx].as_double(), in_matched ? 1.0 : 0.0);
    }
}

TEST_F(MatchingTest, require_that_no_hits_gives_no_match_feature_names) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    world.setup_match_features();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "not_found");
    SearchReply::UP   reply = world.performSearch(*request, 1);
    EXPECT_EQ(reply->hits.size(), 0u);
    MyWorld::verify_match_features(*reply, "f1");
}

TEST_F(MatchingTest,
       require_that_matching_also_returns_hits_when_only_bitvector_is_used_with_multi_threaded_matcher) {
    for (size_t threads = 1; threads <= 16; ++threads) {
        MyWorld world(shared_state());
        world.basicSetup(0, 0);
        world.verbose_a1_result("all");
        SearchRequest::SP request = MyWorld::createSimpleRequest("a1", "all");
        SearchReply::UP   reply = world.performSearch(*request, threads);
        EXPECT_EQ(985u, world.matchingStats.docsMatched());
        EXPECT_EQ(10u, reply->hits.size());
        EXPECT_GT(world.matchingStats.matchTimeAvg(), 0.0000001);
    }
}

TEST_F(MatchingTest, require_that_ranking_is_performed_with_multi_threaded_matcher) {
    for (size_t threads = 1; threads <= 16; ++threads) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.basicResults();
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        SearchReply::UP   reply = world.performSearch(*request, threads);
        EXPECT_EQ(9u, world.matchingStats.docsMatched());
        EXPECT_EQ(9u, world.matchingStats.docsRanked());
        EXPECT_EQ(0u, world.matchingStats.docsReRanked());
        ASSERT_TRUE(reply->hits.size() == 9u);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
        EXPECT_EQ(900.0, reply->hits[0].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
        EXPECT_EQ(800.0, reply->hits[1].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::700").getGlobalId(), reply->hits[2].gid);
        EXPECT_EQ(700.0, reply->hits[2].metric);
        EXPECT_GT(world.matchingStats.matchTimeAvg(), 0.0000001);
        EXPECT_EQ(0.0, world.matchingStats.rerankTimeAvg());
    }
}

TEST_F(MatchingTest, require_that_reranking_is_performed_with_multi_threaded_matcher) {
    for (size_t threads = 1; threads <= 16; ++threads) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.setupSecondPhaseRanking();
        world.basicResults();
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        SearchReply::UP   reply = world.performSearch(*request, threads);
        EXPECT_EQ(9u, world.matchingStats.docsMatched());
        EXPECT_EQ(9u, world.matchingStats.docsRanked());
        EXPECT_EQ(3u, world.matchingStats.docsReRanked());
        ASSERT_TRUE(reply->hits.size() == 9u);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
        EXPECT_EQ(1800.0, reply->hits[0].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
        EXPECT_EQ(1600.0, reply->hits[1].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::700").getGlobalId(), reply->hits[2].gid);
        EXPECT_EQ(1400.0, reply->hits[2].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::600").getGlobalId(), reply->hits[3].gid);
        EXPECT_EQ(600.0, reply->hits[3].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::500").getGlobalId(), reply->hits[4].gid);
        EXPECT_EQ(500.0, reply->hits[4].metric);
        EXPECT_GT(world.matchingStats.matchTimeAvg(), 0.0000001);
        EXPECT_GT(world.matchingStats.rerankTimeAvg(), 0.0000001);
    }
}

TEST_F(MatchingTest, require_that_nan_second_phase_score_is_mapped_to_negative_infinity) {
    MyWorld world(shared_state());
    world.basicSetup(); // heap size 10, so all 9 hits are re-ranked
    // Second phase score is attribute(a2) (= 2 * docid), except for doc 900, which gets NaN
    world.config.add("rankingExpression(nan_for_900).rankingScript", "if(attribute(a1) == 900, 0/0, attribute(a2))");
    world.config.add(indexproperties::rank::SecondPhase::NAME, "rankingExpression(nan_for_900)");
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    SearchReply::UP   reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(1600.0, reply->hits[0].metric);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[8].gid);
    EXPECT_EQ(-std::numeric_limits<double>::infinity(), reply->hits[8].metric);
}

TEST_F(MatchingTest, require_that_reranking_is_not_diverse_when_not_requested_to_be) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setupSecondPhaseRanking();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    world.verify_diversity_filter(*request, false);
}

using namespace search::fef::indexproperties::matchphase;

TEST_F(MatchingTest, require_that_reranking_is_diverse_when_requested_to_be) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setupSecondPhaseRanking();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    auto&             rankProperies = request->propertiesMap.lookupCreate(MapNames::RANK);
    rankProperies.add(DiversityAttribute::NAME, "a2")
        .add(DiversityMinGroups::NAME, "3")
        .add(DiversityCutoffStrategy::NAME, "strict");
    world.verify_diversity_filter(*request, true);
}

TEST_F(MatchingTest, require_that_reranking_is_diverse_with_diversity_1_of_1) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setupSecondPhaseRanking();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    auto&             rankProperies = request->propertiesMap.lookupCreate(MapNames::RANK);
    rankProperies.add(DiversityAttribute::NAME, "a2")
        .add(DiversityMinGroups::NAME, "3")
        .add(DiversityCutoffStrategy::NAME, "strict");
    SearchReply::UP reply = world.performSearch(*request, 1);
    EXPECT_EQ(9u, world.matchingStats.docsMatched());
    EXPECT_EQ(9u, world.matchingStats.docsRanked());
    EXPECT_EQ(3u, world.matchingStats.docsReRanked());
    ASSERT_TRUE(reply->hits.size() == 9u);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(1800.0, reply->hits[0].metric);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
    EXPECT_EQ(1600.0, reply->hits[1].metric);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::700").getGlobalId(), reply->hits[2].gid);
    EXPECT_EQ(1400.0, reply->hits[2].metric);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::600").getGlobalId(), reply->hits[3].gid);
    EXPECT_EQ(600.0, reply->hits[3].metric);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::500").getGlobalId(), reply->hits[4].gid);
    EXPECT_EQ(500.0, reply->hits[4].metric);
}

TEST_F(MatchingTest, require_that_reranking_is_diverse_with_diversity_1_of_10) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setupSecondPhaseRanking();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    auto&             rankProperies = request->propertiesMap.lookupCreate(MapNames::RANK);
    rankProperies.add(DiversityAttribute::NAME, "a3")
        .add(DiversityMinGroups::NAME, "3")
        .add(DiversityCutoffStrategy::NAME, "strict");
    SearchReply::UP reply = world.performSearch(*request, 1);
    EXPECT_EQ(9u, world.matchingStats.docsMatched());
    EXPECT_EQ(9u, world.matchingStats.docsRanked());
    EXPECT_EQ(1u, world.matchingStats.docsReRanked());
    ASSERT_TRUE(reply->hits.size() == 9u);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(1800.0, reply->hits[0].metric);
    // TODO This is of course incorrect until the selectBest method sees everything.
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
    EXPECT_EQ(800.0, reply->hits[1].metric);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::700").getGlobalId(), reply->hits[2].gid);
    EXPECT_EQ(700.0, reply->hits[2].metric);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::600").getGlobalId(), reply->hits[3].gid);
    EXPECT_EQ(600.0, reply->hits[3].metric);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::500").getGlobalId(), reply->hits[4].gid);
    EXPECT_EQ(500.0, reply->hits[4].metric);
}

TEST_F(MatchingTest, require_that_sortspec_can_be_used_with_multi_threaded_matcher) {
    for (size_t threads = 1; threads <= 16; ++threads) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.basicResults();
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        request->sortSpec = "+a1";
        SearchReply::UP reply = world.performSearch(*request, threads);
        ASSERT_EQ(9u, reply->hits.size());
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::100").getGlobalId(), reply->hits[0].gid);
        EXPECT_EQ(zero_rank_value, reply->hits[0].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::200").getGlobalId(), reply->hits[1].gid);
        EXPECT_EQ(zero_rank_value, reply->hits[1].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::300").getGlobalId(), reply->hits[2].gid);
        EXPECT_EQ(zero_rank_value, reply->hits[2].metric);
        EXPECT_FALSE(reply->sortIndex.empty());
        EXPECT_FALSE(reply->sortData.empty());
    }
}

TEST_F(MatchingTest, require_that_feature_sort_orders_hits_without_activating_ranking) {
    for (size_t threads = 1; threads <= 16; ++threads) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.setup_sort_feature_by_a1();
        world.basicResults();
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        request->sortSpec = "-feature(by_a1)";
        SearchReply::UP reply = world.performSearch(*request, threads);
        ASSERT_EQ(9u, reply->hits.size());
        EXPECT_EQ(9u, world.matchingStats.docsMatched());
        EXPECT_EQ(0u, world.matchingStats.docsRanked());
        EXPECT_EQ(0u, world.matchingStats.docsReRanked());
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
        EXPECT_EQ(zero_rank_value, reply->hits[0].metric);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::100").getGlobalId(), reply->hits[8].gid);
        EXPECT_FALSE(reply->sortIndex.empty());
        EXPECT_FALSE(reply->sortData.empty());
    }
}

TEST_F(MatchingTest, require_that_feature_sort_takes_query_token_covering_all_threads) {
    for (size_t threads : {1, 3, 8}) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.setup_sort_feature_by_a1();
        world.basicResults();
        world.queryLimiter.configure(4, 1.0, std::numeric_limits<uint32_t>::max());
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        request->sortSpec = "-feature(by_a1)";
        // hold all capacity; the query must wait for it before matching
        auto            blocker = world.queryLimiter.getQueryToken(vespalib::Doom::never(), 4);
        SearchReply::UP reply;
        std::thread     thread([&] { reply = world.performSearch(*request, threads); });
        EXPECT_TRUE(wait_until([&] { return world.queryLimiter.num_waiting() > 0; }));
        EXPECT_EQ(4, world.queryLimiter.active_threads());
        blocker.reset();
        thread.join();
        ASSERT_EQ(9u, reply->hits.size());
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
        EXPECT_EQ(0, world.queryLimiter.active_threads());
    }
}

TEST_F(MatchingTest, require_that_attribute_sort_does_not_take_query_token) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    // per-thread tokens are never needed with this min hits
    world.queryLimiter.configure(4, 1.0, std::numeric_limits<uint32_t>::max());
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "+a1";
    auto              blocker = world.queryLimiter.getQueryToken(vespalib::Doom::never(), 4);
    std::atomic<bool> done(false);
    SearchReply::UP   reply;
    std::thread       thread([&] {
        reply = world.performSearch(*request, 3);
        done = true;
    });
    // a query token taken by mistake would queue behind the blocker until doom
    EXPECT_TRUE(wait_until([&] { return done || world.queryLimiter.num_waiting() > 0; }));
    EXPECT_EQ(0u, world.queryLimiter.num_waiting());
    EXPECT_EQ(4, world.queryLimiter.active_threads());
    blocker.reset();
    thread.join();
    EXPECT_TRUE(done);
    ASSERT_EQ(9u, reply->hits.size());
}

namespace {

// An index recording the posting list prefetch parameters seen when posting lists are fetched.
struct PrefetchProbeIndex : FakeIndexSearchable {
    using Seen = std::vector<std::optional<PostingListPrefetchParams>>;
    struct Probe : FakeBlueprint {
        Seen& seen;
        Probe(const FieldSpec& field, Seen& seen_in) : FakeBlueprint(field, FakeResult().doc(10)), seen(seen_in) {}
        void fetchPostings(const ExecuteInfo& info) override {
            auto* prefetch = info.posting_list_prefetch();
            seen.push_back(prefetch ? std::make_optional(prefetch->params()) : std::nullopt);
        }
    };
    Seen seen;
    using FakeIndexSearchable::createBlueprint;
    search::queryeval::Blueprint::UP createBlueprint(const IRequestContext&, const FieldSpec& field, const Node&,
                                                     MatchDataLayout&) override {
        return std::make_unique<Probe>(field, seen);
    }
};

} // namespace

TEST(PostingListPrefetchSettingsTest, snapshot_is_not_affected_by_later_changes) {
    PostingListPrefetchSettings settings;
    auto                        before = settings.get();
    ASSERT_TRUE(before);
    EXPECT_EQ(PostingListPrefetchParams(), *before);
    PostingListPrefetchParams params;
    params.enabled = true;
    params.max_query_hints = 7;
    settings.set(params);
    EXPECT_EQ(params, *settings.get());
    EXPECT_EQ(PostingListPrefetchParams(), *before);
}

TEST_F(MatchingTest, require_that_posting_list_prefetch_can_be_changed_between_queries) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    auto probe = std::make_shared<PrefetchProbeIndex>();
    dynamic_cast<IndexCollection&>(world.searchContext.getIndexes()).append(2, probe);
    auto matcher = world.createMatcher(); // the same matcher serves all queries
    auto request = MyWorld::createSimpleRequest("f1", "spread");
    auto run_query = [&]() {
        probe->seen.clear();
        search::fef::Properties            overrides;
        search::queryeval::QuerySetupStats setup_stats;
        auto mtf = matcher->create_match_tools_factory(*request, world.searchContext, world.attributeContext,
                                                       world.metaStore, overrides, ttb(), nullptr, setup_stats,
                                                       world.searchContext.getDocIdLimit(), true);
        return probe->seen;
    };
    using Seen = PrefetchProbeIndex::Seen;
    EXPECT_EQ(Seen({std::nullopt}), run_query());
    PostingListPrefetchParams params;
    params.enabled = true;
    params.max_query_hints = 7;
    world.prefetch_settings.set(params);
    EXPECT_EQ(Seen({params}), run_query());
    params.enabled = false;
    world.prefetch_settings.set(params);
    EXPECT_EQ(Seen({std::nullopt}), run_query());
}

TEST_F(MatchingTest, require_that_duplicate_feature_sort_clauses_share_an_ordinal) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1) +feature(by_a1)";
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
}

TEST_F(MatchingTest, require_that_second_phase_is_not_run_for_unranked_feature_sort) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setupSecondPhaseRanking();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1)";
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_EQ(0u, world.matchingStats.docsRanked());
    EXPECT_EQ(0u, world.matchingStats.docsReRanked());
}

TEST_F(MatchingTest, require_that_second_phase_is_not_run_for_unranked_attribute_sort) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setupSecondPhaseRanking();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "+a1";
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_EQ(0u, world.matchingStats.docsRanked());
    EXPECT_EQ(0u, world.matchingStats.docsReRanked());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::100").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::200").getGlobalId(), reply->hits[1].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::300").getGlobalId(), reply->hits[2].gid);
    EXPECT_EQ(zero_rank_value, reply->hits[0].metric);
}

TEST_F(MatchingTest, require_that_attribute_sort_with_rank_still_reranks) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setupSecondPhaseRanking();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "+a1 -[rank]";
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_EQ(9u, world.matchingStats.docsRanked());
    EXPECT_EQ(3u, world.matchingStats.docsReRanked());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::100").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[8].gid);
}

TEST_F(MatchingTest, require_that_sort_spec_with_only_spaces_is_handled_as_no_sort_spec) {
    auto search = [this](const std::string& sort_spec, uint32_t& docs_ranked) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.basicResults();
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        request->sortSpec = sort_spec;
        SearchReply::UP reply = world.performSearch(*request, 1);
        docs_ranked = world.matchingStats.docsRanked();
        return reply;
    };
    uint32_t        ranked_unsorted = 0;
    uint32_t        ranked_spaces = 0;
    SearchReply::UP unsorted = search("", ranked_unsorted);
    SearchReply::UP spaces = search("   ", ranked_spaces);
    EXPECT_EQ(9u, ranked_unsorted);
    EXPECT_EQ(ranked_unsorted, ranked_spaces);
    EXPECT_TRUE(unsorted->sortData.empty());
    EXPECT_TRUE(spaces->sortData.empty());
    ASSERT_EQ(unsorted->hits.size(), spaces->hits.size());
    for (size_t i = 0; i < unsorted->hits.size(); ++i) {
        EXPECT_EQ(unsorted->hits[i].gid, spaces->hits[i].gid);
        EXPECT_EQ(unsorted->hits[i].metric, spaces->hits[i].metric);
    }
}

TEST_F(MatchingTest, require_that_unknown_sort_feature_fails_closed) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(nope)";
    SearchReply::UP reply = world.performSearch(*request, 1);
    EXPECT_TRUE(reply->hits.empty());
    EXPECT_EQ(0u, reply->coverage.getCovered());
    EXPECT_GT(reply->coverage.getActive(), 0u);
}

TEST_F(MatchingTest, require_that_zero_hit_feature_sort_returns_no_sort_data) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1)";
    request->maxhits = 0;
    SearchReply::UP reply = world.performSearch(*request, 1);
    EXPECT_TRUE(reply->hits.empty());
    EXPECT_EQ(9u, reply->totalHitCount);
    EXPECT_EQ(9u, world.matchingStats.docsMatched());
    EXPECT_EQ(0u, world.matchingStats.docsRanked());
    EXPECT_TRUE(reply->sortIndex.empty());
    EXPECT_TRUE(reply->sortData.empty());
}

TEST_F(MatchingTest, require_that_feature_sort_with_rank_keeps_ranking) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1) -[rank]";
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_EQ(9u, world.matchingStats.docsRanked());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(900.0, reply->hits[0].metric);
}

TEST_F(MatchingTest, require_that_first_phase_drop_skips_sort_rows) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1) -[rank]";
    request->propertiesMap.lookupCreate(MapNames::RANK).add(FirstPhaseRankScoreDropLimit::NAME, "550");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(4u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::700").getGlobalId(), reply->hits[2].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::600").getGlobalId(), reply->hits[3].gid);
}

TEST_F(MatchingTest, require_that_second_phase_drop_skips_unused_sort_rows) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setupSecondPhaseRanking();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1) -[rank]";
    request->propertiesMap.lookupCreate(MapNames::RANK).add(SecondPhaseRankScoreDropLimit::NAME, "1500");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(2u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
}

TEST_F(MatchingTest, require_that_mixed_feature_attribute_rank_sort_tuple_works) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1) +a1 -[rank]";
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_EQ(9u, world.matchingStats.docsRanked());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::100").getGlobalId(), reply->hits[8].gid);
    EXPECT_EQ(900.0, reply->hits[0].metric);
    EXPECT_FALSE(reply->sortData.empty());
}

TEST_F(MatchingTest, require_that_bm25_sort_feature_unpacks) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_bm25();
    world.searchContext.idx(0).getFake().addResult("f1", "foo", FakeResult().doc(10).doc(20).doc(30));
    FakeResult spread;
    // Interleaved num_occs/field_length, not pos(): BM25 reads getNumOccs().
    // Identical TFs (or skipped unpack) would not produce this descending order.
    for (uint32_t i = 1; i <= 9; ++i) {
        spread.doc(i * 100).num_occs(i).field_length(10);
    }
    world.searchContext.idx(0).getFake().addResult("f1", "spread", spread);
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(title_bm25)";
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_EQ(0u, world.matchingStats.docsRanked());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::800").getGlobalId(), reply->hits[1].gid);
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::100").getGlobalId(), reply->hits[8].gid);
    EXPECT_EQ(zero_rank_value, reply->hits[0].metric);
    EXPECT_FALSE(reply->sortData.empty());
}

TEST_F(MatchingTest, require_that_sort_features_are_profiled) {
    for (bool use_global_depth : {false, true}) {
        for (size_t threads : {size_t(1), size_t(4)}) {
            MyWorld world(shared_state());
            world.basicSetup();
            world.setup_sort_feature_by_a1();
            world.setup_sort_feature_bm25();
            world.basicResults();
            SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
            request->sortSpec = "-feature(by_a1) -feature(title_bm25)";
            if (use_global_depth) {
                enable_tracing(*request).profile_depth(3);
            } else {
                enable_tracing(*request).sort_features_profile_depth(3);
            }
            SearchReply::UP reply = world.performSearch(*request, threads);
            ASSERT_EQ(9u, reply->hits.size());
            const std::string label =
                "global depth=" + std::to_string(use_global_depth) + " threads=" + std::to_string(threads);
            auto sort_walk = walk_profile_tag(*request, "sort_features_profiling");
            EXPECT_EQ(std::vector<size_t>(threads, 1), sort_walk.entries_per_thread) << label;
            EXPECT_EQ(2u, sort_walk.root_counts.size()) << label;
            EXPECT_EQ(9, sort_walk.root_counts["rank feature attribute(a1)"]) << label;
            EXPECT_EQ(9, sort_walk.root_counts["rank feature bm25(f1)"]) << label;
        }
    }
}

TEST_F(MatchingTest, require_that_idle_threads_report_sort_features_profiling) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    // "foo" matches docs 10, 20 and 30, which are all in the first thread's docid range.
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "foo");
    request->sortSpec = "-feature(by_a1)";
    enable_tracing(*request).sort_features_profile_depth(3);
    SearchReply::UP reply = world.performSearch(*request, 4);
    ASSERT_EQ(3u, reply->hits.size());
    auto sort_walk = walk_profile_tag(*request, "sort_features_profiling");
    EXPECT_EQ(std::vector<size_t>(4, 1), sort_walk.entries_per_thread);
    EXPECT_EQ(1u, sort_walk.entries_with_roots);
    EXPECT_EQ(3, sort_walk.root_counts["rank feature attribute(a1)"]);
}

TEST_F(MatchingTest, require_that_sort_and_first_phase_profiles_are_independent) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.setup_sort_feature_bm25();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1) -feature(title_bm25) -[rank]";
    enable_tracing(*request).sort_features_profile_depth(3).first_phase_profile_depth(3);
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    auto sort_walk = walk_profile_tag(*request, "sort_features_profiling");
    ASSERT_TRUE(sort_walk.present);
    EXPECT_EQ(2u, sort_walk.root_counts.size());
    EXPECT_EQ(9, sort_walk.root_counts["rank feature attribute(a1)"]);
    EXPECT_EQ(9, sort_walk.root_counts["rank feature bm25(f1)"]);
    auto first_walk = walk_profile_tag(*request, "first_phase_profiling");
    ASSERT_TRUE(first_walk.present);
    EXPECT_EQ(1u, first_walk.root_counts.size());
    EXPECT_EQ(9, first_walk.root_counts["rank feature attribute(a1)"]);
}

TEST_F(MatchingTest, require_that_sort_features_profiling_is_absent_at_depth_zero) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1)";
    enable_tracing(*request).match_profile_depth(3);
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_TRUE(walk_profile_tag(*request, "match_profiling").present);
    EXPECT_FALSE(walk_profile_tag(*request, "sort_features_profiling").present);
}

TEST_F(MatchingTest, require_that_sort_features_profiling_is_absent_without_feature_sort) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "+a1";
    enable_tracing(*request).profile_depth(3);
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_TRUE(walk_profile_tag(*request, "match_profiling").present);
    EXPECT_FALSE(walk_profile_tag(*request, "sort_features_profiling").present);
}

TEST_F(MatchingTest, require_that_sort_features_profiling_counts_shared_executors_once) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_expr("by_x", "attribute(a1) + rankingExpression(c)");
    world.setup_sort_feature_expr("by_y", "attribute(a1) * rankingExpression(c)");
    world.config.add("rankingExpression(c).rankingScript", "3");
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_x) -feature(by_y)";
    enable_tracing(*request).sort_features_profile_depth(3);
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    auto sort_walk = walk_profile_tag(*request, "sort_features_profiling");
    ASSERT_TRUE(sort_walk.present);
    // One program: the constant is computed once at setup, and the shared
    // attribute under the first sort level to evaluate it for each hit.
    EXPECT_EQ(3u, sort_walk.root_counts.size());
    EXPECT_EQ(9, sort_walk.root_counts["function by_x"]);
    EXPECT_EQ(9, sort_walk.root_counts["function by_y"]);
    EXPECT_EQ(1, sort_walk.root_counts["function c"]);
    EXPECT_EQ(1u, sort_walk.child_counts["function by_x"].size());
    EXPECT_EQ(9, sort_walk.child_counts["function by_x"]["rank feature attribute(a1)"]);
    EXPECT_EQ(0u, sort_walk.child_counts["function by_y"].size());
    EXPECT_EQ(0u, sort_walk.child_counts["function c"].size());
}

TEST_F(MatchingTest, require_that_feature_sort_levels_follow_the_sort_spec) {
    for (bool with_unselected : {false, true}) {
        MyWorld world(shared_state());
        world.basicSetup();
        // The seeds, attribute(a1) and rankingExpression(by_neg), are kept sorted by name.
        world.setup_sort_feature_by_a1();
        world.setup_sort_feature_expr("by_neg", "0 - attribute(a1)");
        if (with_unselected) {
            world.setup_sort_feature_bm25();
        }
        world.basicResults();
        const std::string label = "with_unselected=" + std::to_string(with_unselected);
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        request->sortSpec = "-feature(by_neg) -feature(by_a1)";
        SearchReply::UP reply = world.performSearch(*request, 1);
        ASSERT_EQ(9u, reply->hits.size()) << label;
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::100").getGlobalId(), reply->hits[0].gid) << label;
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[8].gid) << label;
        request->sortSpec = "-feature(by_a1) -feature(by_neg)";
        reply = world.performSearch(*request, 1);
        ASSERT_EQ(9u, reply->hits.size()) << label;
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::900").getGlobalId(), reply->hits[0].gid) << label;
        EXPECT_EQ(document::DocumentId("id:ns:searchdocument::100").getGlobalId(), reply->hits[8].gid) << label;
    }
}

TEST_F(MatchingTest, require_that_unselected_sort_features_do_not_force_unpack) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.setup_sort_feature_bm25();
    world.basicResults();
    EXPECT_FALSE(world.sort_needs_unpack({"by_a1"}));
    EXPECT_TRUE(world.sort_needs_unpack({"title_bm25"}));
    EXPECT_TRUE(world.sort_needs_unpack({"by_a1", "title_bm25"}));
}

TEST_F(MatchingTest, require_that_sort_features_profiling_is_absent_when_tracing_is_off) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1)";
    request->trace().sort_features_profile_depth(3).match_profile_depth(3);
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(9u, reply->hits.size());
    EXPECT_FALSE(walk_profile_tag(*request, "sort_features_profiling").present);
}

ExpressionNode::UP createAttr() {
    return std::make_unique<AttributeNode>("a1");
}

TEST_F(MatchingTest, require_that_grouping_is_performed_with_multi_threaded_matcher) {
    for (size_t threads = 1; threads <= 16; ++threads) {
        MyWorld world(shared_state());
        world.basicSetup();
        world.basicResults();
        SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
        {
            vespalib::nbostream     buf;
            vespalib::NBOSerializer os(buf);
            uint32_t                n = 1;
            os << n;
            Grouping grequest;
            grequest.setRoot(Group().addResult(SumAggregationResult().setExpression(createAttr())));
            grequest.serialize(os);
            request->groupSpec.assign(buf.data(), buf.data() + buf.size());
        }
        SearchReply::UP reply = world.performSearch(*request, threads);
        {
            vespalib::nbostream     buf(&reply->groupResult[0], reply->groupResult.size());
            vespalib::NBOSerializer is(buf);
            uint32_t                n;
            is >> n;
            EXPECT_EQ(1u, n);
            Grouping gresult;
            gresult.deserialize(is);
            Grouping gexpect;
            gexpect.setRoot(Group().addResult(
                SumAggregationResult().setExpression(createAttr()).resultForUnitTest(Int64ResultNode(4500))));
            EXPECT_EQ(gexpect.root().asString(), gresult.root().asString());
        }
        EXPECT_GT(world.matchingStats.groupingTimeAvg(), 0.0000001);
    }
}

TEST_F(MatchingTest, require_that_zero_hit_grouping_still_groups_with_feature_sort_spec) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_sort_feature_by_a1();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->sortSpec = "-feature(by_a1)";
    request->maxhits = 0;
    {
        vespalib::nbostream     buf;
        vespalib::NBOSerializer os(buf);
        uint32_t                n = 1;
        os << n;
        Grouping grequest;
        grequest.setRoot(Group().addResult(SumAggregationResult().setExpression(createAttr())));
        grequest.serialize(os);
        request->groupSpec.assign(buf.data(), buf.data() + buf.size());
    }
    SearchReply::UP reply = world.performSearch(*request, 1);
    EXPECT_TRUE(reply->hits.empty());
    EXPECT_EQ(9u, reply->totalHitCount);
    EXPECT_EQ(9u, world.matchingStats.docsMatched());
    EXPECT_EQ(0u, world.matchingStats.docsRanked());
    EXPECT_GT(reply->coverage.getCovered(), 0u);
    {
        vespalib::nbostream     buf(&reply->groupResult[0], reply->groupResult.size());
        vespalib::NBOSerializer is(buf);
        uint32_t                n;
        is >> n;
        EXPECT_EQ(1u, n);
        Grouping gresult;
        gresult.deserialize(is);
        Grouping gexpect;
        gexpect.setRoot(Group().addResult(
            SumAggregationResult().setExpression(createAttr()).resultForUnitTest(Int64ResultNode(4500))));
        EXPECT_EQ(gexpect.root().asString(), gresult.root().asString());
    }
}

TEST_F(MatchingTest, require_that_summary_features_are_filled) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    DocsumRequest::SP        req = MyWorld::createSimpleDocsumRequest("f1", "foo");
    FeatureSet::SP           fs = world.getSummaryFeatures(*req);
    const FeatureSet::Value* f = nullptr;
    EXPECT_EQ(5u, fs->numFeatures());
    EXPECT_EQ("attribute(a1)", fs->getNames()[0]);
    EXPECT_EQ("matches(f1)", fs->getNames()[1]);
    EXPECT_EQ("rankingExpression(\"reduce(tensor(x[3])(x),sum)\")", fs->getNames()[2]);
    EXPECT_EQ("rankingExpression(\"tensor(x[3])(x)\")", fs->getNames()[3]);
    EXPECT_EQ("value(100)", fs->getNames()[4]);
    EXPECT_EQ(3u, fs->numDocs());
    f = fs->getFeaturesByDocId(10);
    EXPECT_TRUE(f != nullptr);
    EXPECT_EQ(10, f[0].as_double());
    EXPECT_EQ(1, f[1].as_double());
    EXPECT_EQ(100, f[4].as_double());
    f = fs->getFeaturesByDocId(15);
    EXPECT_TRUE(f != nullptr);
    EXPECT_EQ(15, f[0].as_double());
    EXPECT_EQ(0, f[1].as_double());
    EXPECT_EQ(100, f[4].as_double());
    f = fs->getFeaturesByDocId(30);
    EXPECT_TRUE(f != nullptr);
    EXPECT_EQ(30, f[0].as_double());
    EXPECT_EQ(1, f[1].as_double());
    EXPECT_TRUE(f[2].is_double());
    EXPECT_TRUE(!f[2].is_data());
    EXPECT_EQ(f[2].as_double(), 3.0); // 0 + 1 + 2
    EXPECT_TRUE(!f[3].is_double());
    EXPECT_TRUE(f[3].is_data());
    EXPECT_EQ(100, f[4].as_double());
    {
        nbostream buf(f[3].as_data().data, f[3].as_data().size);
        auto      actual = spec_from_value(*SimpleValue::from_stream(buf));
        auto      expect = TensorSpec("tensor(x[3])").add({{"x", 0}}, 0).add({{"x", 1}}, 1).add({{"x", 2}}, 2);
        EXPECT_EQ(actual, expect);
    }
}

TEST_F(MatchingTest, require_that_rank_features_are_filled) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    DocsumRequest::SP        req = MyWorld::createSimpleDocsumRequest("f1", "foo");
    FeatureSet::SP           fs = world.getRankFeatures(*req);
    const FeatureSet::Value* f = nullptr;
    EXPECT_EQ(1u, fs->numFeatures());
    EXPECT_EQ("attribute(a2)", fs->getNames()[0]);
    EXPECT_EQ(3u, fs->numDocs());
    f = fs->getFeaturesByDocId(10);
    EXPECT_TRUE(f != nullptr);
    EXPECT_EQ(20, f[0].as_double());
    f = fs->getFeaturesByDocId(15);
    EXPECT_TRUE(f != nullptr);
    EXPECT_EQ(30, f[0].as_double());
    f = fs->getFeaturesByDocId(30);
    EXPECT_TRUE(f != nullptr);
    EXPECT_EQ(60, f[0].as_double());
}

TEST_F(MatchingTest, require_that_search_session_can_be_cached) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "foo");
    request->propertiesMap.lookupCreate(search::MapNames::CACHES).add("query", "true");
    request->sessionId.push_back('a');
    EXPECT_EQ(0u, world.sessionManager->getSearchStats().numInsert);
    SearchReply::UP reply = world.performSearch(*request, 1);
    EXPECT_EQ(1u, world.sessionManager->getSearchStats().numInsert);
    SearchSession::SP session = world.sessionManager->pickSearch("a");
    ASSERT_TRUE(session.get());
    EXPECT_EQ(request->getTimeOfDoom(), session->getTimeOfDoom());
    EXPECT_EQ("a", session->getSessionId());
}

TEST_F(MatchingTest, require_that_summary_features_can_be_renamed) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.setup_feature_renames();
    world.basicResults();
    DocsumRequest::SP        req = MyWorld::createSimpleDocsumRequest("f1", "foo");
    FeatureSet::SP           fs = world.getSummaryFeatures(*req);
    const FeatureSet::Value* f = nullptr;
    EXPECT_EQ(5u, fs->numFeatures());
    EXPECT_EQ("attribute(a1)", fs->getNames()[0]);
    EXPECT_EQ("foobar", fs->getNames()[1]);
    EXPECT_EQ("rankingExpression(\"reduce(tensor(x[3])(x),sum)\")", fs->getNames()[2]);
    EXPECT_EQ("tensor(x[3])(x)", fs->getNames()[3]);
    EXPECT_EQ(3u, fs->numDocs());
    f = fs->getFeaturesByDocId(30);
    EXPECT_TRUE(f != nullptr);
    EXPECT_TRUE(f[2].is_double());
    EXPECT_TRUE(f[3].is_data());
}

TEST_F(MatchingTest, require_that_getSummaryFeatures_can_use_cached_query_setup) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "foo");
    request->propertiesMap.lookupCreate(search::MapNames::CACHES).add("query", "true");
    request->sessionId.push_back('a');
    world.performSearch(*request, 1);

    DocsumRequest::SP docsum_request(new DocsumRequest); // no stack dump
    docsum_request->sessionId = request->sessionId;
    docsum_request->propertiesMap.lookupCreate(search::MapNames::CACHES).add("query", "true");
    docsum_request->hits.emplace_back();
    docsum_request->hits.back().docid = 30;

    FeatureSet::SP fs = world.getSummaryFeatures(*docsum_request);
    ASSERT_EQ(5u, fs->numFeatures());
    EXPECT_EQ("attribute(a1)", fs->getNames()[0]);
    EXPECT_EQ("matches(f1)", fs->getNames()[1]);
    EXPECT_EQ("rankingExpression(\"reduce(tensor(x[3])(x),sum)\")", fs->getNames()[2]);
    EXPECT_EQ("rankingExpression(\"tensor(x[3])(x)\")", fs->getNames()[3]);
    EXPECT_EQ("value(100)", fs->getNames()[4]);
    ASSERT_EQ(1u, fs->numDocs());
    const auto* f = fs->getFeaturesByDocId(30);
    ASSERT_TRUE(f);
    EXPECT_EQ(30, f[0].as_double());
    EXPECT_EQ(100, f[4].as_double());

    // getSummaryFeatures can be called multiple times.
    fs = world.getSummaryFeatures(*docsum_request);
    ASSERT_EQ(5u, fs->numFeatures());
    EXPECT_EQ("attribute(a1)", fs->getNames()[0]);
    EXPECT_EQ("matches(f1)", fs->getNames()[1]);
    EXPECT_EQ("rankingExpression(\"reduce(tensor(x[3])(x),sum)\")", fs->getNames()[2]);
    EXPECT_EQ("rankingExpression(\"tensor(x[3])(x)\")", fs->getNames()[3]);
    EXPECT_EQ("value(100)", fs->getNames()[4]);
    ASSERT_EQ(1u, fs->numDocs());
    f = fs->getFeaturesByDocId(30);
    ASSERT_TRUE(f);
    EXPECT_EQ(30, f[0].as_double());
    EXPECT_EQ(100, f[4].as_double());
}

void count_f1_matches(FeatureSet& fs, double& sum) {
    ASSERT_TRUE(fs.getNames().size() > 1);
    ASSERT_EQ(fs.getNames()[1], "matches(f1)");
    sum = 0.0;
    for (size_t i = 0; i < fs.numDocs(); ++i) {
        auto* f = fs.getFeaturesByIndex(i);
        sum += f[1].as_double();
    }
}

TEST_F(MatchingTest, require_that_getSummaryFeatures_prefers_cached_query_setup) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    SearchRequest::SP request = MyWorld::createSimpleRequest("f1", "spread");
    request->propertiesMap.lookupCreate(search::MapNames::CACHES).add("query", "true");
    request->sessionId.push_back('a');
    world.performSearch(*request, 1);

    DocsumRequest::SP req = MyWorld::createSimpleDocsumRequest("f1", "foo");
    req->sessionId = request->sessionId;
    req->propertiesMap.lookupCreate(search::MapNames::CACHES).add("query", "true");
    FeatureSet::SP fs = world.getSummaryFeatures(*req);
    EXPECT_EQ(5u, fs->numFeatures());
    EXPECT_EQ(3u, fs->numDocs());
    double sum = 0.0;
    ASSERT_NO_FATAL_FAILURE(count_f1_matches(*fs, sum));
    EXPECT_EQ(0.0, sum); // "spread" has no hits

    // Empty cache
    auto pruneTime = vespalib::steady_clock::now() + 600s;
    world.sessionManager->pruneTimedOutSessions(pruneTime);

    fs = world.getSummaryFeatures(*req);
    EXPECT_EQ(5u, fs->numFeatures());
    EXPECT_EQ(3u, fs->numDocs());
    ASSERT_NO_FATAL_FAILURE(count_f1_matches(*fs, sum));
    EXPECT_EQ(2.0, sum); // "foo" has two hits
}

TEST_F(MatchingTest, require_that_match_params_are_set_up_straight_with_ranking_on) {
    MatchParams p(10, 2, 4, 0.7, 0.75, 0, 1, true, true);
    ASSERT_EQ(10u, p.numDocs);
    ASSERT_EQ(2u, p.heapSize);
    ASSERT_EQ(4u, p.arraySize);
    ASSERT_EQ(0.7, p.first_phase_rank_score_drop_limit.value());
    ASSERT_EQ(0.75, p.second_phase_rank_score_drop_limit.value());
    ASSERT_EQ(0u, p.offset);
    ASSERT_EQ(1u, p.hits);
}

TEST_F(MatchingTest, require_that_match_params_can_turn_off_rank_score_drop_limits) {
    MatchParams p(10, 2, 4, std::nullopt, std::nullopt, 0, 1, true, true);
    ASSERT_EQ(10u, p.numDocs);
    ASSERT_EQ(2u, p.heapSize);
    ASSERT_EQ(4u, p.arraySize);
    ASSERT_FALSE(p.first_phase_rank_score_drop_limit.has_value());
    ASSERT_FALSE(p.second_phase_rank_score_drop_limit.has_value());
    ASSERT_EQ(0u, p.offset);
    ASSERT_EQ(1u, p.hits);
}

TEST_F(MatchingTest,
       require_that_match_params_are_set_up_straight_with_ranking_on_arraySize_is_atleast_the_size_of_heapSize) {
    MatchParams p(10, 6, 4, 0.7, std::nullopt, 1, 1, true, true);
    ASSERT_EQ(10u, p.numDocs);
    ASSERT_EQ(6u, p.heapSize);
    ASSERT_EQ(6u, p.arraySize);
    ASSERT_EQ(0.7, p.first_phase_rank_score_drop_limit.value());
    ASSERT_FALSE(p.second_phase_rank_score_drop_limit.has_value());
    ASSERT_EQ(1u, p.offset);
    ASSERT_EQ(1u, p.hits);
}

TEST_F(
    MatchingTest,
    require_that_match_params_are_set_up_straight_with_ranking_on_arraySize_is_atleast_the_size_of_hits_plus_offset) {
    MatchParams p(10, 6, 4, 0.7, std::nullopt, 4, 4, true, true);
    ASSERT_EQ(10u, p.numDocs);
    ASSERT_EQ(6u, p.heapSize);
    ASSERT_EQ(8u, p.arraySize);
    ASSERT_EQ(0.7, p.first_phase_rank_score_drop_limit.value());
    ASSERT_EQ(4u, p.offset);
    ASSERT_EQ(4u, p.hits);
}

TEST_F(MatchingTest, require_that_match_params_are_capped_by_numDocs) {
    MatchParams p(1, 6, 4, 0.7, std::nullopt, 4, 4, true, true);
    ASSERT_EQ(1u, p.numDocs);
    ASSERT_EQ(1u, p.heapSize);
    ASSERT_EQ(1u, p.arraySize);
    ASSERT_EQ(0.7, p.first_phase_rank_score_drop_limit.value());
    ASSERT_EQ(1u, p.offset);
    ASSERT_EQ(0u, p.hits);
}

TEST_F(MatchingTest, require_that_match_params_are_capped_by_numDocs_and_hits_adjusted_down) {
    MatchParams p(5, 6, 4, 0.7, std::nullopt, 4, 4, true, true);
    ASSERT_EQ(5u, p.numDocs);
    ASSERT_EQ(5u, p.heapSize);
    ASSERT_EQ(5u, p.arraySize);
    ASSERT_EQ(0.7, p.first_phase_rank_score_drop_limit.value());
    ASSERT_EQ(4u, p.offset);
    ASSERT_EQ(1u, p.hits);
}

TEST_F(MatchingTest, require_that_match_params_are_set_up_straight_with_ranking_off_array_and_heap_size_is_0) {
    MatchParams p(10, 6, 4, 0.7, std::nullopt, 4, 4, true, false);
    ASSERT_EQ(10u, p.numDocs);
    ASSERT_EQ(0u, p.heapSize);
    ASSERT_EQ(0u, p.arraySize);
    ASSERT_EQ(0.7, p.first_phase_rank_score_drop_limit.value());
    ASSERT_EQ(4u, p.offset);
    ASSERT_EQ(4u, p.hits);
}

TEST_F(MatchingTest, require_that_match_phase_limiting_works) {
    for (int s = 0; s <= 1; ++s) {
        for (int i = 0; i <= 6; ++i) {
            bool    enable = (i != 0);
            bool    index_time = (i == 1) || (i == 2) || (i == 5) || (i == 6);
            bool    query_time = (i == 3) || (i == 4) || (i == 5) || (i == 6);
            bool    descending = (i == 2) || (i == 4) || (i == 6);
            bool    use_sorting = (s == 1);
            size_t  want_threads = 75;
            MyWorld world(shared_state());
            world.basicSetup();
            world.verbose_a1_result("all");
            if (enable) {
                if (index_time) {
                    if (query_time) {
                        // inject bogus setup to be overridden by query
                        world.setup_match_phase_limiting("limiter", 10, true);
                    } else {
                        world.setup_match_phase_limiting("limiter", 150, descending);
                    }
                }
                world.add_match_phase_limiting_result("limiter", 152, descending,
                                                      {948, 951, 963, 987, 991, 994, 997});
            }
            SearchRequest::SP request = MyWorld::createSimpleRequest("a1", "all");
            if (query_time) {
                inject_match_phase_limiting(request->propertiesMap.lookupCreate(search::MapNames::RANK), "limiter",
                                            150, descending);
            }
            if (use_sorting) {
                request->sortSpec = "-a1";
            }
            SearchReply::UP reply = world.performSearch(*request, want_threads);
            ASSERT_EQ(10u, reply->hits.size());
            if (enable) {
                EXPECT_EQ(79u, reply->totalHitCount);
                if (!use_sorting) {
                    EXPECT_EQ(997.0, reply->hits[0].metric);
                    EXPECT_EQ(994.0, reply->hits[1].metric);
                    EXPECT_EQ(991.0, reply->hits[2].metric);
                    EXPECT_EQ(987.0, reply->hits[3].metric);
                    EXPECT_EQ(974.0, reply->hits[4].metric);
                    EXPECT_EQ(963.0, reply->hits[5].metric);
                    EXPECT_EQ(961.0, reply->hits[6].metric);
                    EXPECT_EQ(951.0, reply->hits[7].metric);
                    EXPECT_EQ(948.0, reply->hits[8].metric);
                    EXPECT_EQ(935.0, reply->hits[9].metric);
                }
            } else {
                EXPECT_EQ(985u, reply->totalHitCount);
                if (!use_sorting) {
                    EXPECT_EQ(999.0, reply->hits[0].metric);
                    EXPECT_EQ(998.0, reply->hits[1].metric);
                    EXPECT_EQ(997.0, reply->hits[2].metric);
                    EXPECT_EQ(996.0, reply->hits[3].metric);
                }
            }
        }
    }
}

TEST_F(MatchingTest, require_that_arithmetic_used_for_rank_drop_limit_works) {
    double small = -HUGE_VAL;
    double limit = -std::numeric_limits<feature_t>::quiet_NaN();
    EXPECT_TRUE(!(small <= limit));
}

TEST_F(MatchingTest, require_that_termwise_limit_is_set_correctly_for_first_phase_ranking_program) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.basicResults();
    EXPECT_EQ(1.0, world.get_first_phase_termwise_limit());
    world.set_property(indexproperties::matching::TermwiseLimit::NAME, "0.02");
    EXPECT_EQ(0.02, world.get_first_phase_termwise_limit());
}

TEST_F(MatchingTest, require_that_fields_are_tagged_with_data_type) {
    MyWorld world(shared_state());
    world.basicSetup();
    auto int32_field = world.get_field_info("a1");
    auto string_field = world.get_field_info("f1");
    auto tensor_field = world.get_field_info("tensor_field");
    auto predicate_field = world.get_field_info("predicate_field");
    ASSERT_TRUE(bool(int32_field));
    ASSERT_TRUE(bool(string_field));
    ASSERT_TRUE(bool(tensor_field));
    ASSERT_TRUE(bool(predicate_field));
    EXPECT_EQ(int32_field->get_data_type(), FieldInfo::DataType::INT32);
    EXPECT_EQ(string_field->get_data_type(), FieldInfo::DataType::STRING);
    EXPECT_EQ(tensor_field->get_data_type(), FieldInfo::DataType::TENSOR);
    EXPECT_EQ(predicate_field->get_data_type(), FieldInfo::DataType::BOOLEANTREE);
}

TEST_F(MatchingTest, require_that_same_element_search_works) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_same_element_results("foo", "bar");
    SearchRequest::SP request = MyWorld::createSameElementRequest("foo", "bar");
    SearchReply::UP   reply = world.performSearch(*request, 1);
    ASSERT_EQ(1u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::20").getGlobalId(), reply->hits[0].gid);
}

TEST_F(MatchingTest, require_that_elementwise_matches_reports_matching_elements_for_same_element) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_same_element_results("foo", "bar");
    world.config.add(indexproperties::match::Feature::NAME, "elementwise(matches(my),x)");
    SearchRequest::SP request = MyWorld::createSameElementRequest("foo", "bar");
    SearchReply::UP   reply = world.performSearch(*request, 1);
    ASSERT_EQ(1u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::20").getGlobalId(), reply->hits[0].gid);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 1u);
    ASSERT_EQ(reply->match_features.values.size(), names.size());
    auto decode = [&](const std::string& name) {
        const auto& value = reply->match_features.values[feature_index(names, name)];
        EXPECT_TRUE(value.is_data());
        nbostream buf(value.as_data().data, value.as_data().size);
        return spec_from_value(*SimpleValue::from_stream(buf));
    };
    // doc 20 has my.a1 matching elements {2,3} and my.f1 matching elements {1,2}; only element 2 matches both
    EXPECT_EQ(decode("elementwise(matches(my),x)"), TensorSpec("tensor<float>(x{})").add({{"x", "2"}}, 1.0));
}

TEST_F(MatchingTest, require_that_labeled_reports_matching_elements_of_labeled_same_element_item) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_same_element_results("foo", "bar");
    const std::string name = R"(labeled(item,"label:l","fields:f","elements:e"))";
    world.config.add(indexproperties::match::Feature::NAME, name);
    auto request = MyWorld::createRequest(make_same_element_stack_dump("my", "a1", "foo", "f1", "bar", 7));
    request->propertiesMap.lookupCreate(MapNames::RANK).add("vespa.label.s.id", "7");
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(1u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::20").getGlobalId(), reply->hits[0].gid);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 1u);
    ASSERT_EQ(reply->match_features.values.size(), names.size());
    const auto& value = reply->match_features.values[feature_index(names, name)];
    ASSERT_TRUE(value.is_data());
    nbostream buf(value.as_data().data, value.as_data().size);
    // doc 20 has my.a1 matching elements {2,3} and my.f1 matching elements {1,2}; only element 2 matches both
    EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)),
              TensorSpec("tensor<float>(e{},f{},l{})").add({{"e", "2"}, {"f", "my"}, {"l", "s"}}, 1.0));
}

TEST_F(MatchingTest, require_that_same_element_search_works_for_virtual_field_with_only_indexes) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_struct_fields();
    world.add_index_only_same_element_results("foo", "bar");
    auto            request = MyWorld::createRequest(make_index_only_same_element_stack_dump("foo", "bar"));
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(1u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::20").getGlobalId(), reply->hits[0].gid);
}

TEST_F(MatchingTest, require_that_elementwise_matches_reports_matching_elements_for_virtual_field_with_only_indexes) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_struct_fields();
    world.add_index_only_same_element_results("foo", "bar");
    world.config.add(indexproperties::match::Feature::NAME, "elementwise(matches(ix),x)");
    auto            request = MyWorld::createRequest(make_index_only_same_element_stack_dump("foo", "bar"));
    SearchReply::UP reply = world.performSearch(*request, 1);
    ASSERT_EQ(1u, reply->hits.size());
    EXPECT_EQ(document::DocumentId("id:ns:searchdocument::20").getGlobalId(), reply->hits[0].gid);
    const auto& names = reply->match_features.names;
    ASSERT_EQ(names.size(), 1u);
    ASSERT_EQ(reply->match_features.values.size(), names.size());
    const auto& value = reply->match_features.values[feature_index(names, "elementwise(matches(ix),x)")];
    ASSERT_TRUE(value.is_data());
    nbostream buf(value.as_data().data, value.as_data().size);
    EXPECT_EQ(spec_from_value(*SimpleValue::from_stream(buf)),
              TensorSpec("tensor<float>(x{})").add({{"x", "2"}}, 1.0));
}

TEST_F(MatchingTest, require_that_invalid_queries_are_handled) {
    MyWorld world(shared_state());
    world.basicSetup();
    SearchRequest::SP request = MyWorld::createRequest("This is an invalid query!");
    SearchReply::UP   reply = world.performSearch(*request, 1);
    EXPECT_EQ(reply->hits.size(), 0u);
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_same_element_blueprint) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_same_element_results("foo", "bar");
    auto                   request = MyWorld::create_docsum_request(make_same_element_stack_dump("foo", "bar"), {20});
    MatchingElementsFields fields;
    fields.add_mapping("my", "my.a1");
    fields.add_mapping("my", "my.f1");
    auto        result = world.get_matching_elements(*request, fields);
    const auto& list = result->get_matching_elements(20, "my");
    ASSERT_EQ(list.size(), 1u);
    EXPECT_EQ(list[0], 2u);
}

TEST_F(MatchingTest,
       require_that_docsum_matcher_can_extract_matching_elements_from_same_element_blueprint_with_only_indexes) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_struct_fields();
    world.add_index_only_same_element_results("foo", "bar");
    auto request = MyWorld::create_docsum_request(make_index_only_same_element_stack_dump("foo", "bar"), {10, 20});
    MatchingElementsFields fields;
    fields.add_mapping("ix", "ix.f1");
    fields.add_mapping("ix", "ix.f2");
    auto result = world.get_matching_elements(*request, fields);
    EXPECT_TRUE(result->get_matching_elements(10, "ix").empty());
    const auto& list = result->get_matching_elements(20, "ix");
    ASSERT_EQ(list.size(), 1u);
    EXPECT_EQ(list[0], 2u);
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_single_struct_field_index_term) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_struct_fields();
    world.add_index_only_single_term_results("foo");
    auto request = MyWorld::create_docsum_request(make_simple_stack_dump("ix.f1", "foo"), {10, 20});
    auto result = world.get_matching_elements(*request, make_ix_fields());
    EXPECT_EQ((std::vector<uint32_t>{1}), result->get_matching_elements(10, "ix"));
    EXPECT_EQ((std::vector<uint32_t>{0, 2}), result->get_matching_elements(20, "ix"));
    EXPECT_TRUE(result->get_matching_elements(20, "ix.f1").empty());
}

TEST_F(MatchingTest,
       require_that_docsum_matcher_can_extract_matching_elements_from_nested_map_of_struct_field_index_term) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_map_of_struct_fields();
    world.add_index_only_map_of_struct_results("foo");
    auto request = MyWorld::create_docsum_request(make_simple_stack_dump("mm.value.name", "foo"), {10, 20});
    auto result = world.get_matching_elements(*request, make_mm_fields());
    EXPECT_EQ((std::vector<uint32_t>{2}), result->get_matching_elements(10, "mm"));
    EXPECT_EQ((std::vector<uint32_t>{1, 3}), result->get_matching_elements(20, "mm"));
    EXPECT_TRUE(result->get_matching_elements(10, "mm.value").empty());
    EXPECT_TRUE(result->get_matching_elements(10, "mm.value.name").empty());
}

TEST_F(MatchingTest, require_that_docsum_matcher_merges_matching_elements_from_map_key_and_nested_map_value_index) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_map_of_struct_fields();
    world.add_index_only_map_of_struct_results("foo");
    auto request =
        MyWorld::create_docsum_request(make_equiv_stack_dump("mm.key", "foo", "mm.value.name", "foo"), {10, 20});
    auto result = world.get_matching_elements(*request, make_mm_fields());
    EXPECT_EQ((std::vector<uint32_t>{0, 2}), result->get_matching_elements(10, "mm"));
    EXPECT_EQ((std::vector<uint32_t>{1, 3}), result->get_matching_elements(20, "mm"));
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_near_on_struct_field_index) {
    assert_near_on_struct_field_index(false, {1, 3});
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_onear_on_struct_field_index) {
    assert_near_on_struct_field_index(true, {1});
}

TEST_F(MatchingTest,
       require_that_docsum_matcher_merges_matching_elements_from_near_on_fieldset_over_struct_field_indexes) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_struct_fields();
    world.add_index_only_fieldset();
    world.add_index_only_near_result_in_both_struct_fields();
    auto request = MyWorld::create_docsum_request(make_near_stack_dump(false, "A", "B", "ix_all"), {10});
    auto result = world.get_matching_elements(*request, make_ix_fields());
    EXPECT_EQ((std::vector<uint32_t>{1, 3}), result->get_matching_elements(10, "ix"));
    EXPECT_TRUE(result->get_matching_elements(10, "ix.f1").empty());
    EXPECT_TRUE(result->get_matching_elements(10, "ix.f2").empty());
}

TEST_F(MatchingTest, require_that_docsum_matcher_merges_matching_elements_from_equiv_over_struct_field_indexes) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_struct_fields();
    world.add_index_only_single_term_results("foo");
    auto request = MyWorld::create_docsum_request(make_equiv_stack_dump("ix.f1", "foo", "ix.f2", "foo"), {10, 20});
    auto result = world.get_matching_elements(*request, make_ix_fields());
    EXPECT_EQ((std::vector<uint32_t>{0, 1, 3}), result->get_matching_elements(10, "ix"));
    EXPECT_EQ((std::vector<uint32_t>{0, 2}), result->get_matching_elements(20, "ix"));
}

TEST_F(MatchingTest,
       require_that_docsum_matcher_merges_matching_elements_from_same_element_and_single_struct_field_index_term) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_index_only_struct_fields();
    world.add_index_only_same_element_results("foo", "bar");
    world.add_index_only_single_term_results("baz");
    auto request = MyWorld::create_docsum_request(
        make_index_only_same_element_or_term_stack_dump("foo", "bar", "baz"), {10, 20});
    auto result = world.get_matching_elements(*request, make_ix_fields());
    // doc 10: no same element match, 'baz' in ix.f1 element 1.
    EXPECT_EQ((std::vector<uint32_t>{1}), result->get_matching_elements(10, "ix"));
    // doc 20: same element match in element 2, 'baz' in ix.f1 elements {0, 2}.
    EXPECT_EQ((std::vector<uint32_t>{0, 2}), result->get_matching_elements(20, "ix"));
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_single_attribute_term) {
    MyWorld world(shared_state());
    world.basicSetup();
    world.add_same_element_results("foo", "bar");
    auto                   request = MyWorld::create_docsum_request(make_simple_stack_dump("my.a1", "foo"), {20});
    MatchingElementsFields fields;
    fields.add_mapping("my", "my.a1");
    fields.add_mapping("my", "my.f1");
    auto        result = world.get_matching_elements(*request, fields);
    const auto& list = result->get_matching_elements(20, "my");
    ASSERT_EQ(list.size(), 2u);
    EXPECT_EQ(list[0], 2u);
    EXPECT_EQ(list[1], 3u);
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_near_operator) {
    assert_near_elements(false, std::nullopt, {1, 3});
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_onear_operator) {
    assert_near_elements(true, std::nullopt, {1});
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_near_operator_with_element_gap) {
    assert_near_elements(false, 9, {1, 3, 4, 5, 6});
}

TEST_F(MatchingTest, require_that_docsum_matcher_can_extract_matching_elements_from_onear_operator_with_element_gap) {
    assert_near_elements(true, 9, {1, 4, 5});
}

using FMA = vespalib::FuzzyMatchingAlgorithm;

struct CreateBlueprintParamsFixture {
    BlueprintFactory                    factory;
    search::fef::test::IndexEnvironment index_env;
    RankSetup                           rank_setup;
    Properties                          rank_properties;
    CreateBlueprintParamsFixture(double lower_limit, double upper_limit, double target_hits_max_adjustment_factor,
                                 FMA fuzzy_matching_algorithm)
        : factory(), index_env(), rank_setup(factory, index_env), rank_properties() {
        rank_setup.set_global_filter_lower_limit(lower_limit);
        rank_setup.set_global_filter_upper_limit(upper_limit);
        rank_setup.set_target_hits_max_adjustment_factor(target_hits_max_adjustment_factor);
        rank_setup.set_fuzzy_matching_algorithm(fuzzy_matching_algorithm);
    }
    void set_query_properties(std::string_view lower_limit, std::string_view upper_limit,
                              std::string_view target_hits_max_adjustment_factor,
                              std::string_view fuzzy_matching_algorithm) {
        rank_properties.add(GlobalFilterLowerLimit::NAME, lower_limit);
        rank_properties.add(GlobalFilterUpperLimit::NAME, upper_limit);
        rank_properties.add(TargetHitsMaxAdjustmentFactor::NAME, target_hits_max_adjustment_factor);
        rank_properties.add(FuzzyAlgorithm::NAME, fuzzy_matching_algorithm);
    }
    ~CreateBlueprintParamsFixture();
    CreateBlueprintParams extract(uint32_t active_docids = 9, uint32_t docid_limit = 10) const {
        return MatchToolsFactory::extract_create_blueprint_params(rank_setup, rank_properties, active_docids,
                                                                  docid_limit);
    }
};

CreateBlueprintParamsFixture::~CreateBlueprintParamsFixture() = default;

TEST_F(MatchingTest, create_blueprint_params_are_extracted_from_rank_profile) {
    CreateBlueprintParamsFixture f(0.2, 0.8, 5.0, FMA::DfaTable);
    auto                         params = f.extract();
    EXPECT_EQ(0.2, params.global_filter_lower_limit);
    EXPECT_EQ(0.8, params.global_filter_upper_limit);
    EXPECT_EQ(5.0, params.target_hits_max_adjustment_factor);
    EXPECT_EQ(FMA::DfaTable, params.fuzzy_matching_algorithm);
}

TEST_F(MatchingTest, create_blueprint_params_are_extracted_from_query) {
    CreateBlueprintParamsFixture f(0.2, 0.8, 5.0, FMA::DfaTable);
    f.set_query_properties("0.15", "0.75", "3.0", "dfa_explicit");
    auto params = f.extract();
    EXPECT_EQ(0.15, params.global_filter_lower_limit);
    EXPECT_EQ(0.75, params.global_filter_upper_limit);
    EXPECT_EQ(3.0, params.target_hits_max_adjustment_factor);
    EXPECT_EQ(FMA::DfaExplicit, params.fuzzy_matching_algorithm);
}

TEST_F(MatchingTest, global_filter_params_are_scaled_with_active_hit_ratio) {
    CreateBlueprintParamsFixture f(0.2, 0.8, 5.0, FMA::DfaTable);
    auto                         params = f.extract(5, 10);
    EXPECT_EQ(0.20, params.global_filter_lower_limit);
    EXPECT_EQ(0.48, params.global_filter_upper_limit);
}

TEST_F(MatchingTest, weak_and_stop_word_strategy_is_resolved_correctly) {
    CreateBlueprintParamsFixture f(0.2, 0.8, 5.0, FMA::DfaTable);
    EXPECT_EQ(WeakAndStopWordAdjustLimit::DEFAULT_VALUE, 1.0);
    EXPECT_EQ(WeakAndStopWordDropLimit::DEFAULT_VALUE, 1.0);
    EXPECT_EQ(f.rank_setup.get_weakand_stop_word_adjust_limit(), 1.0);
    EXPECT_EQ(f.rank_setup.get_weakand_stop_word_drop_limit(), 1.0);
    EXPECT_FALSE(f.rank_setup.get_weakand_allow_drop_all());
    auto stop_words = f.extract(5, 1000).weakand_stop_word_strategy;
    EXPECT_FALSE(stop_words.auto_adjust());
    EXPECT_TRUE(stop_words.keep_all());
    EXPECT_FALSE(stop_words.allow_drop_all());
    EXPECT_EQ(stop_words.adjust_distance(uint32_t(-1)), 0);
    EXPECT_FALSE(stop_words.should_drop(uint32_t(-1)));
    f.rank_setup.set_weakand_stop_word_adjust_limit(0.05);
    f.rank_setup.set_weakand_stop_word_drop_limit(0.5);
    f.rank_setup.set_weakand_allow_drop_all(true);
    stop_words = f.extract(5, 1000).weakand_stop_word_strategy;
    EXPECT_EQ(stop_words.adjust_distance(49), 1);
    EXPECT_EQ(stop_words.adjust_distance(50), 0);
    EXPECT_EQ(stop_words.adjust_distance(51), 1);
    EXPECT_FALSE(stop_words.should_drop(500));
    EXPECT_TRUE(stop_words.should_drop(501));
    EXPECT_FALSE(stop_words.keep_all());
    EXPECT_TRUE(stop_words.allow_drop_all());
}

namespace {

struct FakeSortValueProvider : INumericSortValueProvider {
    std::vector<std::string> names;
    explicit FakeSortValueProvider(std::vector<std::string> names_in) : names(std::move(names_in)) {}
    uint32_t ordinal(std::string_view public_name) const override {
        for (uint32_t i = 0; i < names.size(); ++i) {
            if (names[i] == public_name) {
                return i;
            }
        }
        return invalid_ordinal;
    }
    void seek(uint32_t) override {}
    double get(uint32_t) const override { return 0.0; }
    bool failed() const noexcept override { return false; }
    void consumed() override {}
};

} // namespace

TEST(SortBindingTest, feature_sort_binds_when_all_values_are_available) {
    MockAttributeContext  ac;
    FakeSortValueProvider provider({"by_a1"});
    ParsedSortSpec        spec("-feature(by_a1)");
    ResultProcessor::Sort sort(7, vespalib::Doom::never(), ac, &spec, &provider);
    EXPECT_FALSE(sort.feature_binding_failed());
    EXPECT_TRUE(sort.hasSortData());
}

TEST(SortBindingTest, feature_sort_binding_fails_when_a_value_is_unavailable) {
    MockAttributeContext  ac;
    FakeSortValueProvider provider({"by_a1"});
    ParsedSortSpec        spec("-feature(by_a1) +feature(gone)");
    ResultProcessor::Sort sort(7, vespalib::Doom::never(), ac, &spec, &provider);
    EXPECT_TRUE(sort.feature_binding_failed());
    EXPECT_FALSE(sort.hasSortData());
}

TEST(SortBindingTest, feature_sort_binding_fails_without_a_provider) {
    MockAttributeContext  ac;
    ParsedSortSpec        spec("-feature(by_a1)");
    ResultProcessor::Sort sort(7, vespalib::Doom::never(), ac, &spec, nullptr);
    EXPECT_TRUE(sort.feature_binding_failed());
    EXPECT_FALSE(sort.hasSortData());
}

TEST(SortBindingTest, sort_without_features_needs_no_provider) {
    MockAttributeContext  ac;
    ParsedSortSpec        spec("+[rank]");
    ResultProcessor::Sort sort(7, vespalib::Doom::never(), ac, &spec, nullptr);
    EXPECT_FALSE(sort.feature_binding_failed());
    EXPECT_TRUE(sort.hasSortData());
}

TEST(SortBindingTest, failed_attribute_sort_is_not_a_feature_binding_failure) {
    MockAttributeContext  ac;
    ParsedSortSpec        spec("+no_such_attribute");
    ResultProcessor::Sort sort(7, vespalib::Doom::never(), ac, &spec, nullptr);
    EXPECT_FALSE(sort.feature_binding_failed());
    EXPECT_FALSE(sort.hasSortData());
}

namespace {

// Records the stable enum guards looked up.
class RecordingAttributeContext : public MockAttributeContext {
public:
    mutable std::vector<std::string> stable_enum_lookups;
    const IAttributeVector* getAttributeStableEnum(std::string_view name) const override {
        stable_enum_lookups.emplace_back(name);
        return MockAttributeContext::getAttributeStableEnum(name);
    }
};

} // namespace

TEST(ResultProcessorTest, map_key_enum_guard_is_prefetched_before_dispatch) {
    for (size_t num_threads : {1, 4}) {
        SCOPED_TRACE(num_threads);
        RecordingAttributeContext          ac;
        DocumentMetaStore                  meta_store(std::make_shared<bucketdb::BucketDBOwner>());
        SessionManager                     session_mgr(10);
        auto                               valid_lids = search::BitVector::create(0, 10);
        std::atomic<vespalib::steady_time> now(vespalib::steady_clock::now());
        search::grouping::GroupingContext  grouping(*valid_lids, now, vespalib::steady_time::max());
        ResultProcessor rp(ac, meta_store, session_mgr, grouping, "", ParsedSortSpec("+m{\"k\"} +a"), 0, 10);
        rp.prepareThreadContextCreation(num_threads);
        EXPECT_EQ(std::vector<std::string>{"m.key"}, ac.stable_enum_lookups);
    }
}

TEST(ResultProcessorTest, no_enum_guard_is_taken_without_a_sort_spec) {
    RecordingAttributeContext          ac;
    DocumentMetaStore                  meta_store(std::make_shared<bucketdb::BucketDBOwner>());
    SessionManager                     session_mgr(10);
    auto                               valid_lids = search::BitVector::create(0, 10);
    std::atomic<vespalib::steady_time> now(vespalib::steady_clock::now());
    search::grouping::GroupingContext  grouping(*valid_lids, now, vespalib::steady_time::max());
    ResultProcessor                    rp(ac, meta_store, session_mgr, grouping, "", std::nullopt, 0, 10);
    rp.prepareThreadContextCreation(1);
    EXPECT_TRUE(ac.stable_enum_lookups.empty());
}

GTEST_MAIN_RUN_ALL_TESTS()
