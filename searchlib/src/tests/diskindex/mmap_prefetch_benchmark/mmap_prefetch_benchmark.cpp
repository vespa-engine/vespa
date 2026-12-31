// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

/**
 * Benchmark for prefetching (madvise(MADV_WILLNEED)) memory mapped posting lists and
 * bitvectors in DiskTermBlueprint::fetchPostings(), see search::diskindex::FieldIndex::add_posting_list_prefetch()
 * and the proton config search.mmap.prefetch.
 *
 * Usage:
 *   searchlib_mmap_prefetch_benchmark_app build <index_dir> [key=value ...]
 *     docs=10000000        number of documents
 *     words=5000           number of words
 *     min_ratio=0.00001    minimum hit ratio per word
 *     max_ratio=0.01       maximum hit ratio per word (log-uniform between min and max)
 *
 *   searchlib_mmap_prefetch_benchmark_app run <index_dir> [key=value ...]
 *     iterations=20        queries per term count and prefetch setting
 *     terms=50,100,200     number of query terms
 *     op=or                or|and: how the terms are combined
 *     filter=0             1: treat the field as `rank: filter`
 *     unpack=1             1: unpack match data (positions) for each hit, as first-phase ranking does;
 *                          0: only find the matching docids
 *     cold=1               0: keep the page cache warm between queries
 *     advise=sequential    normal|random|sequential: same as search.mmap.advise (proton
 *                          default); random disables page fault readahead
 *     prefetch=off,auto    prefetch settings to compare, each one of
 *                            off     no prefetch
 *                            auto    prefetch strict terms, and non-strict terms expected to touch all their
 *                                    data; only the start of other non-strict terms
 *                                    (search.mmap.prefetch.enabled=true)
 *                            all     prefetch all terms
 *                          optionally followed by a byte limit per posting list or bitvector
 *                          (search.mmap.prefetch.maxbytes), e.g. auto:65536, all:64K, auto:1M,
 *                          a limit on the number of hints per query (maxhintsperquery) and a byte limit per
 *                          query (maxbytesperquery), e.g. auto:0:32:256K. Omitted or 0 means no limit.
 *
 * For a cold run all index files are evicted from the page cache with
 * posix_fadvise(POSIX_FADV_DONTNEED) before each query. The disk index is reopened before each query.
 * Each iteration runs the same random terms with every prefetch setting, rotating the order, and
 * checks that all settings give the same hits. read_kb is the data read from disk per query
 * (read_bytes in /proc/self/io), showing how much more prefetch reads than the query needs. hints is the
 * number of ranges prefetched per query, after merging and chunking.
 */

#include <vespa/check_require.h>
#include <vespa/searchcommon/common/schema.h>
#include <vespa/searchlib/common/tunefileinfo.h>
#include <vespa/searchlib/diskindex/diskindex.h>
#include <vespa/searchlib/diskindex/indexbuilder.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/fef/matchdatalayout.h>
#include <vespa/searchlib/index/docidandfeatures.h>
#include <vespa/searchlib/index/dummyfileheadercontext.h>
#include <vespa/searchlib/query/tree/simplequery.h>
#include <vespa/searchlib/queryeval/blueprint.h>
#include <vespa/searchlib/queryeval/fake_requestcontext.h>
#include <vespa/searchlib/queryeval/intermediate_blueprints.h>
#include <vespa/searchlib/queryeval/posting_list_prefetch.h>
#include <vespa/searchlib/queryeval/searchiterator.h>
#include <vespa/searchlib/test/index/mock_field_length_inspector.h>
#include <vespa/vespalib/util/will_need_advisor.h>

#include <fcntl.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <filesystem>
#include <format>
#include <fstream>
#include <map>
#include <numeric>
#include <optional>
#include <print>
#include <random>
#include <string>
#include <vector>

using search::TuneFileIndexing;
using search::TuneFileSearch;
using search::diskindex::DiskIndex;
using search::diskindex::IndexBuilder;
using search::fef::MatchData;
using search::fef::MatchDataLayout;
using search::index::DocIdAndPosOccFeatures;
using search::index::DummyFileHeaderContext;
using search::index::Schema;
using search::index::test::MockFieldLengthInspector;
using search::query::SimpleStringTerm;
using search::query::Weight;
using search::queryeval::AndBlueprint;
using search::queryeval::Blueprint;
using search::queryeval::ExecuteInfo;
using search::queryeval::FakeRequestContext;
using search::queryeval::FieldSpec;
using search::queryeval::InFlow;
using search::queryeval::IntermediateBlueprint;
using search::queryeval::OrBlueprint;
using search::queryeval::PostingListPrefetch;
using search::queryeval::PostingListPrefetchParams;
using Clock = std::chrono::steady_clock;

namespace {

const std::string field_name("f");
const std::string meta_file_name("benchmark_meta");

class Options {
private:
    std::map<std::string, std::string> _values;

public:
    Options(int argc, char** argv, int first) {
        for (int i = first; i < argc; ++i) {
            std::string arg(argv[i]);
            auto        pos = arg.find('=');
            if (pos == std::string::npos) {
                throw std::invalid_argument(std::format("expected key=value, got '{}'", arg));
            }
            _values[arg.substr(0, pos)] = arg.substr(pos + 1);
        }
    }
    std::string get(const std::string& key, const std::string& default_value) const {
        auto itr = _values.find(key);
        return (itr != _values.end()) ? itr->second : default_value;
    }
    uint32_t get_uint(const std::string& key, uint32_t default_value) const {
        return std::stoul(get(key, std::to_string(default_value)));
    }
    double get_double(const std::string& key, double default_value) const {
        return std::stod(get(key, std::to_string(default_value)));
    }
    bool get_bool(const std::string& key, bool default_value) const {
        return get(key, default_value ? "1" : "0") == "1";
    }
};

std::vector<std::string> split(const std::string& spec, char separator = ',') {
    std::vector<std::string> res;
    size_t                   pos = 0;
    while (pos <= spec.size()) {
        size_t end = std::min(spec.find(separator, pos), spec.size());
        res.push_back(spec.substr(pos, end - pos));
        pos = end + 1;
    }
    return res;
}

struct PrefetchSetting {
    std::string             name;
    PostingListPrefetchParams params;

    PrefetchSetting(std::string name_in, const PostingListPrefetchParams& params_in);
    PrefetchSetting(const PrefetchSetting&);
    ~PrefetchSetting();

    static size_t parse_bytes(const std::string& spec) {
        size_t      pos = 0;
        size_t      value = std::stoull(spec, &pos);
        std::string suffix = spec.substr(pos);
        if (suffix == "K") {
            value *= 1_Ki;
        } else if (suffix == "M") {
            value *= 1_Mi;
        } else if (!suffix.empty()) {
            throw std::invalid_argument(std::format("bad byte limit '{}'", spec));
        }
        return value;
    }
    static PrefetchSetting parse(const std::string& spec) {
        auto            parts = split(spec, ':');
        std::string     mode = parts[0];
        PrefetchSetting res{spec, {}};
        if (mode == "off") {
            CHECK(parts.size() == 1);
            return res;
        }
        if (mode != "auto" && mode != "all") {
            throw std::invalid_argument(std::format("bad prefetch setting '{}'", spec));
        }
        res.params.enabled = true;
        res.params.all_terms = (mode == "all");
        CHECK(parts.size() <= 4);
        res.params.max_bytes = (parts.size() > 1) ? parse_bytes(parts[1]) : 0;
        res.params.max_query_hints = (parts.size() > 2) ? parse_bytes(parts[2]) : 0;
        res.params.max_query_bytes = (parts.size() > 3) ? parse_bytes(parts[3]) : 0;
        return res;
    }
};

PrefetchSetting::PrefetchSetting(std::string name_in, const PostingListPrefetchParams& params_in)
    : name(std::move(name_in)),
      params(params_in) {
}
PrefetchSetting::PrefetchSetting(const PrefetchSetting&) = default;
PrefetchSetting::~PrefetchSetting() = default;

// Bytes this process has caused to be read from storage (includes readahead and page faults).
uint64_t process_read_bytes() {
    std::ifstream in("/proc/self/io");
    std::string   key;
    uint64_t      value = 0;
    while (in >> key >> value) {
        if (key == "read_bytes:") {
            return value;
        }
    }
    return 0;
}

std::string word_name(uint32_t idx) {
    return std::format("w{:07}", idx);
}

Schema make_schema() {
    Schema schema;
    schema.addIndexField(Schema::IndexField(field_name, search::index::schema::DataType::STRING,
                                            search::index::schema::CollectionType::SINGLE));
    return schema;
}

int parse_advise(const std::string& advise) {
    if (advise == "random") {
        return POSIX_FADV_RANDOM;
    }
    if (advise == "sequential") {
        return POSIX_FADV_SEQUENTIAL;
    }
    CHECK(advise == "normal");
    return POSIX_FADV_NORMAL;
}

TuneFileSearch make_tune_file_search(int advise) {
    TuneFileSearch tune_file_search;
    tune_file_search._read.setWantMemoryMap();
    tune_file_search._read.setAdvise(advise);
    return tune_file_search;
}

double ms_since(Clock::time_point start) {
    return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}

template <typename Func> void for_each_index_file(const std::string& index_dir, Func func) {
    for (const auto& entry : std::filesystem::recursive_directory_iterator(index_dir)) {
        if (!entry.is_regular_file()) {
            continue;
        }
        int fd = ::open(entry.path().c_str(), O_RDONLY);
        if (fd >= 0) {
            func(fd);
            ::close(fd);
        }
    }
}

void evict_page_cache(const std::string& index_dir) {
    for_each_index_file(index_dir, [](int fd) { (void)posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED); });
}

uint64_t dir_size(const std::string& dir) {
    uint64_t size = 0;
    for (const auto& entry : std::filesystem::recursive_directory_iterator(dir)) {
        if (entry.is_regular_file()) {
            size += entry.file_size();
        }
    }
    return size;
}

int build(const std::string& index_dir, const Options& opts) {
    uint32_t num_docs = opts.get_uint("docs", 10'000'000);
    uint32_t num_words = opts.get_uint("words", 5000);
    double   min_ratio = opts.get_double("min_ratio", 0.00001);
    double   max_ratio = opts.get_double("max_ratio", 0.01);
    std::filesystem::remove_all(index_dir);
    std::filesystem::create_directories(index_dir);
    Schema                                 schema = make_schema();
    MockFieldLengthInspector               field_length_inspector;
    TuneFileIndexing                       tune_file_indexing;
    DummyFileHeaderContext                 file_header_ctx;
    std::mt19937_64                        rnd(42);
    std::uniform_real_distribution<double> log_ratio(std::log(min_ratio), std::log(max_ratio));
    uint64_t                               total_postings = 0;
    {
        IndexBuilder builder(schema, index_dir, num_docs, num_words, field_length_inspector, tune_file_indexing,
                             file_header_ctx);
        auto         field_builder = builder.startField(0);
        DocIdAndPosOccFeatures features;
        features.addNextOcc(0, 0, 1, 1);
        features.set_field_length(1);
        features.set_num_occs(1);
        for (uint32_t w = 0; w < num_words; ++w) {
            // Geometric gaps give a random docid set with the wanted hit ratio.
            std::geometric_distribution<uint32_t> gap(std::exp(log_ratio(rnd)));
            field_builder->startWord(word_name(w));
            for (uint64_t docid = 1 + gap(rnd); docid < num_docs; docid += 1 + gap(rnd)) {
                features.set_doc_id(docid);
                field_builder->add_document(features);
                ++total_postings;
            }
            field_builder->endWord();
        }
    }
    std::ofstream(index_dir + "/" + meta_file_name) << num_docs << " " << num_words << "\n";
    for_each_index_file(index_dir, [](int fd) { (void)fsync(fd); });
    std::println("built index: docs={} words={} postings={} size={:.1f} MiB", num_docs, num_words, total_postings,
                 dir_size(index_dir) / double(1_Mi));
    return 0;
}

struct QueryConfig {
    uint32_t docid_limit;
    bool     use_and;
    bool     filter;
    int      advise;
    bool     unpack;
};

struct QueryResult {
    double   fetch_ms = 0.0;
    double   search_ms = 0.0;
    uint32_t hits = 0;
    uint64_t read_bytes = 0;
    size_t   hints = 0; // ranges passed to the kernel
    double total_ms() const noexcept { return fetch_ms + search_ms; }
};

QueryResult run_query(const std::string& index_dir, const QueryConfig& cfg, const PostingListPrefetchParams& params,
                      const std::vector<uint32_t>& words) {
    DiskIndex index(index_dir, {});
    CHECK(index.setup(make_tune_file_search(cfg.advise)));
    FakeRequestContext                     req_ctx;
    MatchDataLayout                        mdl;
    std::unique_ptr<IntermediateBlueprint> root;
    if (cfg.use_and) {
        root = std::make_unique<AndBlueprint>();
    } else {
        root = std::make_unique<OrBlueprint>();
    }
    for (uint32_t w : words) {
        SimpleStringTerm term(word_name(w), field_name, 0, Weight(1));
        FieldSpec        field(field_name, 0, mdl.allocTermField(0), cfg.filter);
        root->addChild(index.createBlueprint(req_ctx, field, term, mdl));
    }
    Blueprint::UP bp = std::move(root);
    bp->setDocIdLimit(cfg.docid_limit);
    bp->each_node_post_order([&cfg](Blueprint& node) { node.update_flow_stats(cfg.docid_limit); });
    bp = Blueprint::optimize_and_sort(std::move(bp), InFlow(true));

    QueryResult result;
    uint64_t    read_bytes_before = process_read_bytes();
    auto        start = Clock::now();
    { // Same as proton::matching::Query::fetchPostings().
        PostingListPrefetch prefetch(params);
        bp->fetchPostings(ExecuteInfo::create(ExecuteInfo::FULL, params.enabled ? &prefetch : nullptr));
        result.hints = prefetch.advise().ranges;
    }
    result.fetch_ms = ms_since(start);

    start = Clock::now();
    auto md = mdl.createMatchData();
    auto itr = bp->createSearch(*md);
    itr->initRange(1, cfg.docid_limit);
    for (uint32_t docid = itr->seekFirst(1); docid < cfg.docid_limit; docid = itr->seekNext(docid + 1)) {
        if (cfg.unpack) {
            itr->unpack(docid);
        }
        ++result.hits;
    }
    result.search_ms = ms_since(start);
    result.read_bytes = process_read_bytes() - read_bytes_before;
    return result;
}

double percentile(std::vector<double> values, double p) {
    std::sort(values.begin(), values.end());
    size_t idx = std::min(values.size() - 1, size_t(std::ceil(p * values.size())) - 1);
    return values[idx];
}

struct Samples {
    std::vector<double> fetch;
    std::vector<double> search;
    std::vector<double> total;
    double              hits = 0;
    double              read_bytes = 0;
    double              hints = 0;

    void add(const QueryResult& res) {
        fetch.push_back(res.fetch_ms);
        search.push_back(res.search_ms);
        total.push_back(res.total_ms());
        hits += res.hits;
        read_bytes += res.read_bytes;
        hints += res.hints;
    }
};

int run(const std::string& index_dir, const Options& opts) {
    uint32_t    iterations = opts.get_uint("iterations", 20);
    bool        cold = opts.get_bool("cold", true);
    std::string advise = opts.get("advise", "sequential");
    std::string op = opts.get("op", "or");
    CHECK(op == "or" || op == "and");
    std::vector<PrefetchSetting> settings;
    for (const auto& spec : split(opts.get("prefetch", "off,auto"))) {
        settings.push_back(PrefetchSetting::parse(spec));
    }
    QueryConfig cfg{0, op == "and", opts.get_bool("filter", false), parse_advise(advise),
                    opts.get_bool("unpack", true)};
    uint32_t    num_words = 0;
    std::ifstream(index_dir + "/" + meta_file_name) >> cfg.docid_limit >> num_words;
    CHECK(cfg.docid_limit > 0 && num_words > 0);

    auto limits = vespalib::alloc::WillNeedAdvisor::device_read_limits_for_path(index_dir);
    std::println("index: docs={} words={} op={} filter={} unpack={} cold={} advise={} iterations={} "
                 "read_ahead_kb={} max_io_kb={}",
                 cfg.docid_limit, num_words, op, cfg.filter, cfg.unpack, cold, advise, iterations,
                 limits.read_ahead / 1_Ki, limits.max_io / 1_Ki);
    std::println("{:>6} {:>18} {:>10} {:>10} {:>10} {:>10} {:>10} {:>10} {:>8}", "terms", "prefetch", "fetch_p50",
                 "search_p50", "total_p50", "total_p90", "hits_avg", "read_kb", "hints");
    std::mt19937_64       rnd(4711);
    std::vector<uint32_t> all_words(num_words);
    std::iota(all_words.begin(), all_words.end(), 0);
    for (const auto& num_terms_spec : split(opts.get("terms", "50,100,200"))) {
        uint32_t num_terms = std::stoul(num_terms_spec);
        CHECK(num_terms <= num_words);
        std::vector<Samples> samples(settings.size());
        for (uint32_t i = 0; i < iterations; ++i) {
            std::shuffle(all_words.begin(), all_words.end(), rnd);
            std::vector<uint32_t>   words(all_words.begin(), all_words.begin() + num_terms);
            std::optional<uint32_t> hits;
            for (size_t j = 0; j < settings.size(); ++j) {
                size_t s = (i + j) % settings.size(); // rotate which setting runs first
                if (cold) {
                    evict_page_cache(index_dir);
                }
                auto res = run_query(index_dir, cfg, settings[s].params, words);
                CHECK(!hits || *hits == res.hits); // prefetch must not change the result
                hits = res.hits;
                samples[s].add(res);
            }
        }
        for (size_t s = 0; s < settings.size(); ++s) {
            const auto& smp = samples[s];
            std::println("{:>6} {:>18} {:>10.2f} {:>10.2f} {:>10.2f} {:>10.2f} {:>10.0f} {:>10.0f} {:>8.1f}", num_terms,
                         settings[s].name, percentile(smp.fetch, 0.5), percentile(smp.search, 0.5),
                         percentile(smp.total, 0.5), percentile(smp.total, 0.9), smp.hits / iterations,
                         smp.read_bytes / iterations / 1_Ki, smp.hints / iterations);
        }
    }
    return 0;
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 3) {
        std::println(stderr, "usage: {} build|run <index_dir> [key=value ...] (see source for options)", argv[0]);
        return 1;
    }
    std::string cmd(argv[1]);
    std::string index_dir(argv[2]);
    Options     opts(argc, argv, 3);
    if (cmd == "build") {
        return build(index_dir, opts);
    }
    if (cmd == "run") {
        return run(index_dir, opts);
    }
    std::println(stderr, "unknown command '{}'", cmd);
    return 1;
}
