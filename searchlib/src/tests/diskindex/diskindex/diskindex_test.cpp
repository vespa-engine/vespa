// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/searchlib/common/bitvectoriterator.h>
#include <vespa/searchlib/diskindex/disktermblueprint.h>
#include <vespa/searchlib/diskindex/zcposocciterators.h>
#include <vespa/searchlib/fef/matchdatalayout.h>
#include <vespa/searchlib/index/dummyfileheadercontext.h>
#include <vespa/searchlib/query/tree/simplequery.h>
#include <vespa/searchlib/queryeval/booleanmatchiteratorwrapper.h>
#include <vespa/searchlib/queryeval/emptysearch.h>
#include <vespa/searchlib/queryeval/fake_requestcontext.h>
#include <vespa/searchlib/queryeval/leaf_blueprints.h>
#include <vespa/searchlib/queryeval/simpleresult.h>
#include <vespa/searchlib/test/diskindex/testdiskindex.h>
#include <vespa/searchlib/test/fakedata/fakeword.h>
#include <vespa/searchlib/test/fakedata/fpfactory.h>
#include <vespa/searchlib/test/searchiteratorverifier.h>
#include <vespa/searchlib/util/directory_traverse.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/stllike/asciistream.h>
#include <vespa/vespalib/util/size_literals.h>
#include <vespa/searchlib/queryeval/posting_list_prefetch.h>
#include <vespa/vespalib/util/will_need_advisor.h>

#include <filesystem>
#include <format>
#include <set>
#include <tuple>

using search::BitVector;
using search::BitVectorIterator;
using search::DirectoryTraverse;
using search::diskindex::DiskIndex;
using search::diskindex::DiskTermBlueprint;
using search::diskindex::FieldIndex;
using search::diskindex::TestDiskIndex;
using search::diskindex::ZcPosOccIterator;
using search::diskindex::ZcRareWordPosOccIterator;
using search::fakedata::FakePosting;
using search::fakedata::FakeWord;
using search::fakedata::FPFactory;
using search::fakedata::getFPFactory;
using search::fef::FilterThreshold;
using search::fef::TermFieldMatchDataArray;
using search::index::DictionaryLookupResult;
using search::index::DummyFileHeaderContext;
using search::index::PostingListHandle;
using search::index::Schema;
using search::query::SimpleStringTerm;
using search::queryeval::Blueprint;
using search::queryeval::BooleanMatchIteratorWrapper;
using search::queryeval::EmptyBlueprint;
using search::queryeval::EmptySearch;
using search::queryeval::ExecuteInfo;
using search::queryeval::FakeRequestContext;
using search::queryeval::FieldSpec;
using search::queryeval::LeafBlueprint;
using search::queryeval::PostingListPrefetch;
using search::queryeval::PostingListPrefetchParams;
using search::queryeval::SearchIterator;
using search::queryeval::SimpleResult;
using search::test::SearchIteratorVerifier;

namespace {

std::string test_dir("index");

SimpleStringTerm makeTerm(const std::string& term) {
    return SimpleStringTerm(term, "field", 0, search::query::Weight(0));
}

class Verifier : public SearchIteratorVerifier {
public:
    Verifier(FakePosting::SP fp);
    ~Verifier() override;
    SearchIterator::UP create(bool strict) const override {
        (void)strict;
        return SearchIterator::UP(_fp->createIterator(_tfmda));
    }
    std::unique_ptr<SearchIterator> create(bool, const TermFieldMatchDataArray& tfmda) const override {
        return _fp->createIterator(tfmda);
    }
    void verify_hidden_from_ranking() { SearchIteratorVerifier::verify_hidden_from_ranking(_tfmda); }

private:
    TermFieldMatchData      _tfmd;
    TermFieldMatchDataArray _tfmda;
    FakePosting::SP         _fp;
};

Verifier::Verifier(FakePosting::SP fp) : _tfmd(), _tfmda(), _fp(std::move(fp)) {
    if (_fp) {
        _tfmd.setNeedNormalFeatures(_fp->enable_unpack_normal_features());
        _tfmd.setNeedInterleavedFeatures(_fp->enable_unpack_interleaved_features());
    }
    _tfmda.add(&_tfmd);
}

Verifier::~Verifier() = default;

struct EmptySettings {
    bool _empty_field;
    bool _empty_doc;
    bool _empty_word;
    EmptySettings() : _empty_field(false), _empty_doc(false), _empty_word(false) {}
    EmptySettings empty_field() && {
        _empty_field = true;
        return *this;
    }
    EmptySettings empty_doc() && {
        _empty_doc = true;
        return *this;
    }
    EmptySettings empty_word() && {
        _empty_word = true;
        return *this;
    }
};

struct IOSettings {
    bool _use_directio;
    bool _use_mmap;
    bool _use_posting_list_cache;
    IOSettings() : _use_directio(false), _use_mmap(false), _use_posting_list_cache(false) {}
    IOSettings use_directio() && {
        _use_directio = true;
        return *this;
    }
    IOSettings use_mmap() && {
        _use_mmap = true;
        return *this;
    }
    IOSettings use_posting_list_cache() && {
        _use_posting_list_cache = true;
        return *this;
    }
};

class DiskIndexTest : public ::testing::Test, public TestDiskIndex {
private:
    FakeRequestContext _requestContext;

protected:
    DiskIndexTest();
    ~DiskIndexTest() override;
    static void SetUpTestSuite();
    static void TearDownTestSuite();
    void requireThatLookupIsWorking(const EmptySettings& empty_settings);
    void requireThatWeCanReadPostingList(const IOSettings& io_settings);
    void require_that_we_can_get_field_length_info();
    void requireThatWeCanReadBitVector();
    void requireThatBlueprintIsCreated();
    void requireThatBlueprintCanCreateSearchIterators();
    void requireThatSearchIteratorsConforms();
    void require_that_get_stats_works();
    void require_that_prefetch_ranges_are_collected(const IOSettings& io_settings);
    void build_index(const IOSettings& io_settings, const EmptySettings& empty_settings);
    void test_empty_settings(const EmptySettings& empty_settings);
    void test_io_settings(const IOSettings& io_settings);
    SimpleResult search(const FieldIndex& field_index, const DictionaryLookupResult& lookup_result,
                        const PostingListHandle& handle);
    Blueprint::UP create_blueprint(const FieldSpec& field, const search::query::Node& term,
                                   uint32_t docid_limit = 1000);
};

DiskIndexTest::DiskIndexTest() = default;

DiskIndexTest::~DiskIndexTest() = default;

void DiskIndexTest::SetUpTestSuite() {
    DummyFileHeaderContext::setCreator("diskindex_test");
    std::filesystem::path index_path(test_dir);
    std::filesystem::remove_all(index_path);
    std::filesystem::create_directory(index_path);
}

void DiskIndexTest::TearDownTestSuite() {
    std::filesystem::path index_path(test_dir);
    std::filesystem::remove_all(index_path);
}

void DiskIndexTest::requireThatSearchIteratorsConforms() {
    FakePosting::SP tmp;
    Verifier        verTmp(tmp);
    Schema          schema;
    schema.addIndexField(Schema::IndexField("a", Schema::DataType::STRING));
    search::bitcompression::PosOccFieldsParams params;
    params.setSchemaParams(schema, 0);
    search::fakedata::FakeWord fw(verTmp.getDocIdLimit(), verTmp.getExpectedDocIds(), "a", params, 0);
    TermFieldMatchData         md;
    TermFieldMatchDataArray    tfmda;
    tfmda.add(&md);
    std::vector<const FakeWord*> v;
    v.push_back(&fw);
    std::set<std::string> ignored = {"MemTreeOcc",
                                     "MemTreeOcc2",
                                     "FilterOcc",
                                     "ZcFilterOcc",
                                     "ZcNoSkipFilterOcc",
                                     "ZcSkipFilterOcc",
                                     "ZcbFilterOcc",
                                     "EGCompr64FilterOcc",
                                     "EGCompr64LEFilterOcc",
                                     "EGCompr64NoSkipFilterOcc",
                                     "EGCompr64SkipFilterOcc"};
    for (auto postingType : search::fakedata::getPostingTypes()) {
        SCOPED_TRACE(postingType);
        if (ignored.find(postingType) == ignored.end()) {
            std::unique_ptr<FPFactory> ff(getFPFactory(postingType, schema));
            ff->setup(v);
            FakePosting::SP f(ff->make(fw));
            Verifier        verifier(f);
            verifier.verify();
            verifier.verify_hidden_from_ranking();
        }
    }
}

void DiskIndexTest::requireThatLookupIsWorking(const EmptySettings& empty_settings) {
    auto     fieldEmpty = empty_settings._empty_field;
    auto     docEmpty = empty_settings._empty_doc;
    auto     wordEmpty = empty_settings._empty_word;
    uint32_t f1(_schema.getIndexFieldId("f1"));
    uint32_t f2(_schema.getIndexFieldId("f2"));
    uint32_t f3(_schema.getIndexFieldId("f3"));
    auto     r = _index->lookup(f1, "not");
    EXPECT_EQ(0, r.counts._numDocs);
    r = _index->lookup(f1, "w1not");
    EXPECT_EQ(0, r.counts._numDocs);
    r = _index->lookup(f1, "wnot");
    EXPECT_EQ(0, r.counts._numDocs);
    { // field 'f1'
        r = _index->lookup(f1, "w1");
        if (wordEmpty || fieldEmpty || docEmpty) {
            EXPECT_EQ(0, r.counts._numDocs);
        } else {
            EXPECT_EQ(1u, r.wordNum);
            EXPECT_EQ(2u, r.counts._numDocs);
        }
        r = _index->lookup(f1, "w2");
        EXPECT_EQ(0, r.counts._numDocs);
    }
    { // field 'f2'
        r = _index->lookup(f2, "w1");
        if (wordEmpty || fieldEmpty || docEmpty) {
            EXPECT_EQ(0, r.counts._numDocs);
        } else {
            EXPECT_EQ(1u, r.wordNum);
            EXPECT_EQ(3u, r.counts._numDocs);
        }
        r = _index->lookup(f2, "w2");
        if (wordEmpty || fieldEmpty || docEmpty) {
            EXPECT_EQ(0, r.counts._numDocs);
        } else {
            EXPECT_EQ(2u, r.wordNum);
            EXPECT_EQ(17u, r.counts._numDocs);
        }
    }
    { // field 'f3' doesn't exist
        r = _index->lookup(f3, "w1");
        EXPECT_EQ(0, r.counts._numDocs);
        r = _index->lookup(f3, "w2");
        EXPECT_EQ(0, r.counts._numDocs);
    }
}

SimpleResult DiskIndexTest::search(const FieldIndex& field_index, const DictionaryLookupResult& lookup_result,
                                   const PostingListHandle& handle) {
    TermFieldMatchDataArray mda;
    auto                    sb = field_index.create_iterator(lookup_result, handle, mda);
    return SimpleResult().search(*sb, 1000);
}

Blueprint::UP DiskIndexTest::create_blueprint(const FieldSpec& field, const search::query::Node& term,
                                              uint32_t docid_limit) {
    search::fef::MatchDataLayout mdl;
    auto                         b = _index->createBlueprint(_requestContext, field, term, mdl);
    EXPECT_TRUE(mdl.empty());
    b->basic_plan(true, docid_limit);
    b->fetchPostings(search::queryeval::ExecuteInfo::FULL);
    return b;
}

void DiskIndexTest::requireThatWeCanReadPostingList(const IOSettings& io_settings) {
    { // field 'f1'
        auto  r = _index->lookup(0, "w1");
        auto& field_index = _index->get_field_index(0);
        auto  h = field_index.read_posting_list(r);
        if (field_index.is_posting_list_cache_enabled()) {
            EXPECT_GT(96, h._allocSize);
        }
        EXPECT_EQ(SimpleResult({1, 3}), search(field_index, r, h));
        if (io_settings._use_directio && !io_settings._use_mmap) {
            auto directio_handle = field_index.read_uncached_posting_list(r, false);
#ifdef __linux__
            EXPECT_LT(256, directio_handle._allocSize);
#else
            EXPECT_GT(64, directio_handle._allocSize);
#endif
            EXPECT_EQ(SimpleResult({1, 3}), search(field_index, r, directio_handle));
            auto trimmed_directio_handle = field_index.read_uncached_posting_list(r, true);
            EXPECT_GT(96, trimmed_directio_handle._allocSize);
            EXPECT_EQ(SimpleResult({1, 3}), search(field_index, r, trimmed_directio_handle));
        }
    }
}

void DiskIndexTest::require_that_we_can_get_field_length_info() {
    auto info = _index->get_field_length_info("f1");
    EXPECT_EQ(3.5, info.get_average_field_length());
    EXPECT_EQ(21u, info.get_num_samples());
    info = _index->get_field_length_info("f2");
    EXPECT_EQ(4.0, info.get_average_field_length());
    EXPECT_EQ(23u, info.get_num_samples());
    info = _index->get_field_length_info("f3");
    EXPECT_EQ(0.0, info.get_average_field_length());
    EXPECT_EQ(0u, info.get_num_samples());
}

void DiskIndexTest::requireThatWeCanReadBitVector() {
    { // word 'w1'
        auto  r = _index->lookup(1, "w1");
        auto& field_index = _index->get_field_index(1);
        // not bit vector for 'w1'
        auto blr = field_index.lookup_bit_vector(r);
        EXPECT_FALSE(blr.valid());
        EXPECT_TRUE(field_index.read_bit_vector(blr).get() == nullptr);
    }
    { // word 'w2'
        BitVector::UP exp(BitVector::create(32));
        for (uint32_t docId = 1; docId < 18; ++docId) {
            exp->setBit(docId);
        }
        { // field 'f2'
            auto  r = _index->lookup(1, "w2");
            auto& field_index = _index->get_field_index(1);
            auto  blr = field_index.lookup_bit_vector(r);
            EXPECT_TRUE(blr.valid());
            auto bv = field_index.read_bit_vector(blr);
            EXPECT_TRUE(bv.get() != nullptr);
            EXPECT_TRUE(*bv == *exp);
        }
    }
}

void DiskIndexTest::requireThatBlueprintIsCreated() {
    search::fef::MatchDataLayout mdl;
    { // unknown field
        auto b = _index->createBlueprint(_requestContext, FieldSpec("none", 0, 0), makeTerm("w1"), mdl);
        EXPECT_TRUE(dynamic_cast<EmptyBlueprint*>(b.get()) != nullptr);
    }
    { // unknown word
        auto b = _index->createBlueprint(_requestContext, FieldSpec("f1", 0, 0), makeTerm("none"), mdl);
        EXPECT_TRUE(dynamic_cast<EmptyBlueprint*>(b.get()) != nullptr);
    }
    { // known field & word with hits
        auto b = _index->createBlueprint(_requestContext, FieldSpec("f1", 0, 0), makeTerm("w1"), mdl);
        EXPECT_TRUE(dynamic_cast<DiskTermBlueprint*>(b.get()) != nullptr);
        EXPECT_EQ(2u, b->getState().estimate().estHits);
        EXPECT_TRUE(!b->getState().estimate().empty);
    }
    { // known field & word without hits
        auto b = _index->createBlueprint(_requestContext, FieldSpec("f1", 0, 0), makeTerm("w2"), mdl);
        EXPECT_TRUE((dynamic_cast<DiskTermBlueprint*>(b.get()) != nullptr) ||
                    (dynamic_cast<EmptyBlueprint*>(b.get()) != nullptr));
        EXPECT_EQ(0u, b->getState().estimate().estHits);
        EXPECT_TRUE(b->getState().estimate().empty);
    }
    EXPECT_TRUE(mdl.empty());
}

void DiskIndexTest::requireThatBlueprintCanCreateSearchIterators() {
    TermFieldMatchData      md;
    TermFieldMatchDataArray mda;
    mda.add(&md);
    Blueprint::UP      b;
    SearchIterator::UP s;
    SimpleResult       result_f1_w1({1, 3});
    SimpleResult       result_f1_w2;
    SimpleResult       result_f2_w2({1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17});
    auto               upper_bound = Blueprint::FilterConstraint::UPPER_BOUND;
    { // bitvector due to is_filter_field=true
        b = create_blueprint(FieldSpec("f2", 0, 0, true), makeTerm("w2"));
        auto& leaf_b = dynamic_cast<LeafBlueprint&>(*b);
        s = leaf_b.createLeafSearch(mda);
        EXPECT_TRUE(dynamic_cast<BitVectorIterator*>(s.get()) != nullptr);
        EXPECT_EQ(result_f2_w2, SimpleResult().search(*s, 1000));
        EXPECT_EQ(result_f2_w2, SimpleResult().search(*leaf_b.createFilterSearch(upper_bound), 1000));
    }
    { // bitvector due to no ranking needed
        b = create_blueprint(FieldSpec("f2", 0, 0, false), makeTerm("w2"));
        auto& leaf_b = dynamic_cast<LeafBlueprint&>(*b);
        s = leaf_b.createLeafSearch(mda);
        EXPECT_FALSE(dynamic_cast<BitVectorIterator*>(s.get()) != nullptr);
        TermFieldMatchData md2;
        md2.tagAsNotNeeded();
        TermFieldMatchDataArray mda2;
        mda2.add(&md2);
        EXPECT_TRUE(mda2[0]->isNotNeeded());
        s = (dynamic_cast<LeafBlueprint*>(b.get()))->createLeafSearch(mda2);
        EXPECT_TRUE(dynamic_cast<BitVectorIterator*>(s.get()) != nullptr);
        EXPECT_EQ(result_f2_w2, SimpleResult().search(*s, 1000));
        EXPECT_EQ(result_f2_w2, SimpleResult().search(*leaf_b.createFilterSearch(upper_bound), 1000));
    }
    { // fake bitvector (wrapping posocc iterator)
        b = create_blueprint(FieldSpec("f1", 0, 0, true), makeTerm("w1"));
        auto& leaf_b = dynamic_cast<LeafBlueprint&>(*b);
        s = leaf_b.createLeafSearch(mda);
        EXPECT_TRUE(dynamic_cast<BooleanMatchIteratorWrapper*>(s.get()) != nullptr);
        EXPECT_EQ(result_f1_w1, SimpleResult().search(*s, 1000));
        EXPECT_EQ(result_f1_w1, SimpleResult().search(*leaf_b.createFilterSearch(upper_bound), 1000));
    }
    { // posting list iterator
        b = create_blueprint(FieldSpec("f1", 0, 0), makeTerm("w1"));
        auto& leaf_b = dynamic_cast<LeafBlueprint&>(*b);
        s = leaf_b.createLeafSearch(mda);
        ASSERT_TRUE((dynamic_cast<ZcRareWordPosOccIterator<true, false>*>(s.get()) != nullptr) ||
                    (dynamic_cast<ZcPosOccIterator<true, false>*>(s.get()) != nullptr));
        EXPECT_EQ(result_f1_w1, SimpleResult().search(*s, 1000));
        EXPECT_EQ(result_f1_w1, SimpleResult().search(*leaf_b.createFilterSearch(upper_bound), 1000));
    }
    { // bitvector used due to filter threshold set.
        // The term 'w2' hits 17 docs in field 'f2' (bitvector for term exists).
        double threshold = 16.0 / 100.0;
        b = create_blueprint(FieldSpec("f2", 0, 0, FilterThreshold(threshold)), makeTerm("w2"), 100);
        auto& leaf_b = dynamic_cast<LeafBlueprint&>(*b);
        s = leaf_b.createLeafSearch(mda);
        EXPECT_TRUE(dynamic_cast<BitVectorIterator*>(s.get()) != nullptr);
        EXPECT_EQ(result_f2_w2, SimpleResult().search(*s, 100));
        EXPECT_EQ(result_f2_w2, SimpleResult().search(*leaf_b.createFilterSearch(upper_bound), 100));
    }
    { // bitvector used due to filter threshold overridden in the query.
        // The term 'w2' hits 17 docs in field 'f2' (bitvector for term exists).
        double threshold = 16.0 / 100.0;
        _requestContext.get_create_blueprint_params().filter_threshold = threshold;
        b = create_blueprint(FieldSpec("f2", 0, 0), makeTerm("w2"), 100);
        auto& leaf_b = dynamic_cast<LeafBlueprint&>(*b);
        s = leaf_b.createLeafSearch(mda);
        EXPECT_TRUE(dynamic_cast<BitVectorIterator*>(s.get()) != nullptr);
        EXPECT_EQ(result_f2_w2, SimpleResult().search(*s, 100));
        EXPECT_EQ(result_f2_w2, SimpleResult().search(*leaf_b.createFilterSearch(upper_bound), 100));
        _requestContext.get_create_blueprint_params().filter_threshold = std::nullopt;
    }
    { // fake bitvector (wrapping posocc iterator) used due to filter threshold set.
        // The term 'w1' hits 2 docs in field 'f1' (bitvector for term doesn't exist).
        double threshold = 1.0 / 100.0;
        b = create_blueprint(FieldSpec("f1", 0, 0, FilterThreshold(threshold)), makeTerm("w1"), 100);
        auto& leaf_b = dynamic_cast<LeafBlueprint&>(*b);
        s = leaf_b.createLeafSearch(mda);
        EXPECT_TRUE((dynamic_cast<BooleanMatchIteratorWrapper*>(s.get()) != nullptr));
        EXPECT_EQ(result_f1_w1, SimpleResult().search(*s, 100));
        EXPECT_EQ(result_f1_w1, SimpleResult().search(*leaf_b.createFilterSearch(upper_bound), 100));
    }
}

void DiskIndexTest::require_that_prefetch_ranges_are_collected(const IOSettings& io_settings) {
    // Prefetch is chosen per query, not when the index is opened.
    search::TuneFileSearch tune;
    if (io_settings._use_directio) {
        tune._read.setWantDirectIO();
    }
    if (io_settings._use_mmap) {
        tune._read.setWantMemoryMap();
    }
    DiskIndex index(getIndex().getIndexDir(), getIndex().get_posting_list_cache());
    ASSERT_TRUE(index.setup(tune));
    using Range = vespalib::alloc::WillNeedAdvisor::Range;
    // Posting list for 'w1' in 'f1'. The decoder reads a few bytes past its end.
    auto&  f1_index = index.get_field_index(0);
    auto   f1_lookup = f1_index.lookup("w1");
    auto   posting_list = f1_index.read_posting_list(f1_lookup);
    auto   posting_list_start = reinterpret_cast<uintptr_t>(posting_list._mem);
    size_t posting_list_size = f1_index.get_posting_list_file_range(f1_lookup).size() +
                               search::diskindex::ZcPosOccRandRead::decode_prefetch_size;
    // Bitvector for 'w2' in 'f2'.
    auto& f2_index = index.get_field_index(1);
    auto  f2_lookup = f2_index.lookup_bit_vector(f2_index.lookup("w2"));
    auto  bit_vector = f2_index.read_bit_vector(f2_lookup);
    ASSERT_TRUE(bit_vector);
    auto bit_vector_start = reinterpret_cast<uintptr_t>(bit_vector->getStart());
    for (auto [field, word, expected_range] :
         {std::make_tuple(FieldSpec("f1", 0, 0), "w1",
                          Range{posting_list_start, posting_list_start + posting_list_size}),
          std::make_tuple(
              FieldSpec("f2", 0, 0, true), "w2",
              Range{bit_vector_start, bit_vector_start + f2_index.get_bitvector_file_range(f2_lookup).size()})})
    {
        for (bool strict : {true, false}) {
            for (double hit_rate : {1.0, 0.0}) {
                SCOPED_TRACE(std::format("{} strict={} hit_rate={}", word, strict, hit_rate));
                search::fef::MatchDataLayout     mdl;
                PostingListPrefetch              prefetch{PostingListPrefetchParams()};
                auto b = index.createBlueprint(_requestContext, field, makeTerm(word), mdl);
                b->basic_plan(strict, 1000);
                b->fetchPostings(ExecuteInfo::create(ExecuteInfo::create(hit_rate, ExecuteInfo::FULL), &prefetch));
                // Only memory mapped data is prefetched. The data is smaller than what one page fault reads,
                // so a non-strict term reads all of it when its iterator is set up, and all of it is prefetched.
                if (io_settings._use_mmap) {
                    EXPECT_EQ(std::vector<Range>({expected_range}), prefetch.advisor().ranges());
                } else {
                    EXPECT_TRUE(prefetch.advisor().empty());
                }
            }
        }
    }
}

void DiskIndexTest::build_index(const IOSettings& io_settings, const EmptySettings& empty_settings) {
    vespalib::asciistream name;
    int                   io_settings_num = 1;
    if (io_settings._use_directio) {
        io_settings_num += 1;
    }
    if (io_settings._use_mmap) {
        io_settings_num += 2;
    }
    if (io_settings._use_posting_list_cache) {
        io_settings_num += 4;
    }
    name << test_dir << "/" << io_settings_num;
    if (empty_settings._empty_field) {
        name << "fe";
    } else {
        buildSchema();
    }
    if (empty_settings._empty_doc) {
        name << "de";
    }
    if (empty_settings._empty_word) {
        name << "we";
    }
    openIndex(std::string(name.view()), io_settings._use_directio, io_settings._use_mmap,
              io_settings._use_posting_list_cache, empty_settings._empty_field, empty_settings._empty_doc,
              empty_settings._empty_word);
    EXPECT_NE(std::chrono::system_clock::time_point(), _index->create_and_freeze_times().freeze_time());
    EXPECT_NE(std::chrono::steady_clock::duration::zero(), _index->create_and_freeze_times().get_flush_duration());
}

void DiskIndexTest::require_that_get_stats_works() {
    auto  stats = getIndex().get_stats(false);
    auto& schema = getIndex().getSchema();
    EXPECT_LT(0, stats.sizeOnDisk());
    EXPECT_EQ(DirectoryTraverse::get_tree_size(getIndex().getIndexDir()), stats.sizeOnDisk());
    auto field_stats = stats.get_field_stats();
    EXPECT_EQ(schema.getNumIndexFields(), field_stats.size());
    for (auto& field : schema.getIndexFields()) {
        auto& field_name = field.getName();
        ASSERT_TRUE(field_stats.contains(field_name));
        EXPECT_LT(0, field_stats[field_name].size_on_disk());
        EXPECT_GT(stats.sizeOnDisk(), field_stats[field_name].size_on_disk());
    }
}

void DiskIndexTest::test_empty_settings(const EmptySettings& empty_settings) {
    build_index(IOSettings(), empty_settings);
    requireThatLookupIsWorking(empty_settings);
    require_that_get_stats_works();
}

void DiskIndexTest::test_io_settings(const IOSettings& io_settings) {
    EmptySettings empty_settings;
    build_index(io_settings, empty_settings);
    requireThatLookupIsWorking(empty_settings);
    requireThatWeCanReadPostingList(io_settings);
    require_that_we_can_get_field_length_info();
    requireThatWeCanReadBitVector();
    requireThatBlueprintIsCreated();
    requireThatBlueprintCanCreateSearchIterators();
    require_that_get_stats_works();
    auto posting_list_cache = getIndex().get_posting_list_cache();
    if (io_settings._use_posting_list_cache) {
        ASSERT_TRUE(posting_list_cache);
        auto stats = posting_list_cache->get_stats();
        EXPECT_EQ(2, stats.misses);
        EXPECT_EQ(3, stats.hits);
    } else {
        ASSERT_FALSE(posting_list_cache);
    }
    require_that_prefetch_ranges_are_collected(io_settings);
}

TEST(DiskIndexPrefetchTest, prefetch_size_depends_on_strictness_and_expected_seeks) {
    PostingListPrefetchParams params;
    constexpr size_t                unit = 128_Ki;
    constexpr uint32_t              docid_limit = 1u << 20; // exact hit rates below
    size_t                          first_hint_size = unit;
    auto                            size = [&](size_t bytes, bool strict, double hit_rate) {
        return FieldIndex::prefetch_size(bytes, strict, hit_rate, docid_limit, params, unit, first_hint_size);
    };
    // strict terms prefetch everything
    EXPECT_EQ(10 * unit, size(10 * unit, true, 0.0));
    // non-strict terms always read the first unit
    EXPECT_EQ(1000u, size(1000, false, 0.0));
    EXPECT_EQ(unit, size(unit, false, 0.0));
    EXPECT_EQ(unit, size(10 * unit, false, 0.0));
    // and one more unit per expected seek: 1 + 9 seeks cover 10 units
    EXPECT_EQ(unit, size(10 * unit, false, 8.0 / docid_limit));
    EXPECT_EQ(10 * unit, size(10 * unit, false, 9.0 / docid_limit));
    EXPECT_EQ(10 * unit + 1, size(10 * unit + 1, false, 10.0 / docid_limit));
    EXPECT_EQ(unit, size(10 * unit + 1, false, 9.0 / docid_limit));
    // the first unit is cut to fit in one hint when the data does not start on a page boundary
    first_hint_size = unit - 1000;
    EXPECT_EQ(unit - 1000, size(10 * unit, false, 0.0));
    // but data that is prefetched in full is not cut
    EXPECT_EQ(unit, size(unit, false, 0.0));
    EXPECT_EQ(10 * unit, size(10 * unit, false, 9.0 / docid_limit));
    EXPECT_EQ(10 * unit, size(10 * unit, true, 0.0));
    // and a hint larger than the unit does not extend it
    first_hint_size = 8 * unit;
    EXPECT_EQ(unit, size(10 * unit, false, 0.0));
    first_hint_size = unit;
    // all_terms prefetches everything for non-strict terms too
    params.all_terms = true;
    EXPECT_EQ(10 * unit, size(10 * unit, false, 0.0));
    // max_bytes limits all
    params.max_bytes = 4096;
    EXPECT_EQ(4096u, size(10 * unit, true, 0.0));
    EXPECT_EQ(1000u, size(1000, true, 0.0));
    params.all_terms = false;
    EXPECT_EQ(4096u, size(10 * unit, false, 0.0));
}

TEST_F(DiskIndexTest, empty_settings_empty_field_empty_doc_empty_word) {
    test_empty_settings(EmptySettings().empty_field().empty_doc().empty_word());
}

TEST_F(DiskIndexTest, empty_settings_empty_field_empty_doc) {
    test_empty_settings(EmptySettings().empty_field().empty_doc());
}

TEST_F(DiskIndexTest, empty_settings_empty_field_empty_word) {
    test_empty_settings(EmptySettings().empty_field().empty_word());
}

TEST_F(DiskIndexTest, empty_settings_empty_field) {
    test_empty_settings(EmptySettings().empty_field());
}

TEST_F(DiskIndexTest, empty_settings_empty_doc_empty_word) {
    test_empty_settings(EmptySettings().empty_doc().empty_word());
}

TEST_F(DiskIndexTest, empty_settings_empty_doc) {
    test_empty_settings(EmptySettings().empty_doc());
}

TEST_F(DiskIndexTest, empty_settings_empty_word) {
    test_empty_settings(EmptySettings().empty_word());
}

TEST_F(DiskIndexTest, io_settings_normal) {
    test_io_settings(IOSettings());
}

TEST_F(DiskIndexTest, io_settings_directio) {
    test_io_settings(IOSettings().use_directio());
}

TEST_F(DiskIndexTest, io_settings_mmap) {
    test_io_settings(IOSettings().use_mmap());
}

TEST_F(DiskIndexTest, io_settings_directio_mmap) {
    test_io_settings(IOSettings().use_directio().use_mmap());
}

TEST_F(DiskIndexTest, io_settings_directio_posting_list_cache) {
    test_io_settings(IOSettings().use_directio().use_posting_list_cache());
}

TEST_F(DiskIndexTest, search_iterators_conformance) {
    requireThatSearchIteratorsConforms();
}

} // namespace

GTEST_MAIN_RUN_ALL_TESTS()
