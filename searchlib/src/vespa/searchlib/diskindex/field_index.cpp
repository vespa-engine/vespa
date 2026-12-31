// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "field_index.h"

#include "fileheader.h"
#include "pagedict4randread.h"

#include <vespa/check_require.h>
#include <vespa/searchlib/common/bitvector.h>
#include <vespa/searchlib/common/read_stats.h>
#include <vespa/searchlib/queryeval/searchiterator.h>
#include <vespa/searchlib/util/disk_space_calculator.h>
#include <vespa/vespalib/util/will_need_advisor.h>

#include <fcntl.h>
#include <unistd.h>

#include <filesystem>

#include <vespa/log/log.h>
LOG_SETUP(".diskindex.field_index");

using search::index::BitVectorDictionaryLookupResult;
using search::index::DictionaryLookupResult;
using search::index::PostingListHandle;
using search::index::PostingListOffsetAndCounts;

namespace search::diskindex {

namespace {

const std::vector<std::string> field_file_names{"boolocc.bdat",    "boolocc.idx",      "posocc.dat.compressed",
                                                "dictionary.pdat", "dictionary.spdat", "dictionary.ssdat"};

const size_t page_size = getpagesize();

} // namespace

std::atomic<uint64_t> FieldIndex::_file_id_source(0);

FieldIndex::LockedFieldIndexIoStats::LockedFieldIndexIoStats() noexcept : _stats(), _mutex() {
}

FieldIndex::LockedFieldIndexIoStats::~LockedFieldIndexIoStats() = default;

FieldIndex::FieldIndex()
    : _posting_file(),
      _bit_vector_dict(),
      _dict(),
      _file_id(0),
      _size_on_disk(0),
      _io_stats(std::make_shared<LockedFieldIndexIoStats>()),
      _posting_list_cache(),
      _posting_list_cache_enabled(false),
      _bitvector_cache_enabled(false),
      _field_id(0),
      _create_and_freeze_times(),
      _prefetch() {
}

FieldIndex::FieldIndex(uint32_t field_id, std::shared_ptr<IPostingListCache> posting_list_cache) : FieldIndex() {
    _field_id = field_id;
    _posting_list_cache = std::move(posting_list_cache);
    _posting_list_cache_enabled = _posting_list_cache && _posting_list_cache->enabled_for_posting_lists();
    _bitvector_cache_enabled = _posting_list_cache && _posting_list_cache->enabled_for_bitvectors();
}

FieldIndex::FieldIndex(FieldIndex&&) = default;

FieldIndex::~FieldIndex() = default;

uint64_t FieldIndex::calculate_size_on_disk(const std::string& dir, const std::vector<std::string>& file_names) {
    uint64_t            size_on_disk = DiskSpaceCalculator::directory_placeholder_size();
    std::error_code     ec;
    DiskSpaceCalculator calc;
    for (auto& file_name : file_names) {
        // Note: dir ends with slash
        std::filesystem::path path(dir + file_name);
        auto                  size = std::filesystem::file_size(path, ec);
        if (!ec) {
            size_on_disk += calc(size);
        }
    }
    return size_on_disk;
}

uint64_t FieldIndex::calculate_field_index_size_on_disk(const std::string& field_dir) {
    return calculate_size_on_disk(field_dir, field_file_names);
}

bool FieldIndex::open_dictionary(const std::string& field_dir, const TuneFileSearch& tune_file_search) {
    std::string dictName = field_dir + "/dictionary";
    auto        dict = std::make_unique<PageDict4RandRead>();
    if (!dict->open(dictName, tune_file_search._read)) {
        LOG(error, "Could not open disk dictionary '%s'", dictName.c_str());
        return false;
    }
    _dict = std::move(dict);
    _create_and_freeze_times.merge(_dict->create_and_freeze_times());
    return true;
}

bool FieldIndex::open(const std::string& field_dir, const TuneFileSearch& tune_file_search) {
    std::string postingName = field_dir + "posocc.dat.compressed";

    DiskPostingFile::SP     pFile;
    BitVectorDictionary::SP bDict;
    FileHeader              fileHeader;
    bool                    dynamicK = false;
    if (fileHeader.taste(postingName, tune_file_search._read)) {
        if (fileHeader.getVersion() == 1 && fileHeader.getBigEndian() && fileHeader.getFormats().size() == 2 &&
            fileHeader.getFormats()[0] == DiskPostingFileDynamicKReal::getIdentifier() &&
            fileHeader.getFormats()[1] == DiskPostingFileDynamicKReal::getSubIdentifier())
        {
            dynamicK = true;
        } else if (fileHeader.getVersion() == 1 && fileHeader.getBigEndian() && fileHeader.getFormats().size() == 2 &&
                   fileHeader.getFormats()[0] == DiskPostingFileReal::getIdentifier() &&
                   fileHeader.getFormats()[1] == DiskPostingFileReal::getSubIdentifier())
        {
            dynamicK = false;
        } else {
            LOG(error, "Could not detect format for posocc file read %s", postingName.c_str());
        }
    }
    pFile = dynamicK ? std::make_shared<DiskPostingFileDynamicKReal>() : std::make_shared<DiskPostingFileReal>();
    auto tune_file_search_posting_list = tune_file_search.get_tune_file_search_posting_list();
    if (!pFile->open(postingName, tune_file_search_posting_list)) {
        LOG(error, "Could not open posting list file '%s'", postingName.c_str());
        return false;
    }

    bDict = std::make_shared<BitVectorDictionary>();
    if (!bDict->open(field_dir, tune_file_search._read, BitVectorKeyScope::PERFIELD_WORDS)) {
        LOG(error, "Could not open bit vector dictionary in '%s'", field_dir.c_str());
        return false;
    }
    _posting_file = std::move(pFile);
    _bit_vector_dict = std::move(bDict);
    _prefetch = Prefetch();
    _prefetch.tune = tune_file_search._prefetch;
    if (_prefetch.tune.enabled) {
        auto limits = vespalib::alloc::WillNeedAdvisor::device_read_limits_for_path(postingName);
        _prefetch.max_range_size = limits.max_will_need();
        _prefetch.fault_read_size =
            (tune_file_search_posting_list.getAdvise() == POSIX_FADV_RANDOM) ? page_size : limits.read_ahead;
        std::error_code ec;
        _prefetch.posting_file_size = std::filesystem::file_size(postingName, ec);
        if (ec) {
            _prefetch.posting_file_size = 0;
        }
    }
    _file_id = get_next_file_id();
    _size_on_disk = calculate_field_index_size_on_disk(field_dir);
    _create_and_freeze_times.merge(_posting_file->create_and_freeze_times());
    _create_and_freeze_times.merge(_bit_vector_dict->create_and_freeze_times());
    return true;
}

void FieldIndex::reuse_files(const FieldIndex& rhs) {
    _posting_file = rhs._posting_file;
    _bit_vector_dict = rhs._bit_vector_dict;
    _file_id = rhs._file_id;
    _size_on_disk = rhs._size_on_disk;
    _io_stats = rhs._io_stats;
    _prefetch = rhs._prefetch;
    _create_and_freeze_times.merge(_posting_file->create_and_freeze_times());
    _create_and_freeze_times.merge(_bit_vector_dict->create_and_freeze_times());
}

DictionaryLookupResult FieldIndex::lookup(std::string_view word) const {
    DictionaryLookupResult     lookup_result;
    PostingListOffsetAndCounts offsetAndCounts;
    _dict->lookup(word, lookup_result.wordNum, offsetAndCounts);
    lookup_result.counts.swap(offsetAndCounts._counts);
    lookup_result.bitOffset = offsetAndCounts._offset;
    return lookup_result;
}

PostingListHandle FieldIndex::read_uncached_posting_list(const DictionaryLookupResult& lookup_result,
                                                         bool                          trim) const {
    auto handle = _posting_file->read_posting_list(lookup_result);
    CHECK(handle._read_bytes != 0);
    _io_stats->add_uncached_read_operation(handle._read_bytes);
    if (trim) {
        _posting_file->consider_trim_posting_list(lookup_result, handle,
                                                  0.2); // Trim posting list if more than 20% bloat
    }
    return handle;
}

PostingListHandle FieldIndex::read(const IPostingListCache::Key& key, IPostingListCache::Context& ctx) const {
    ctx.cache_miss = true;
    DictionaryLookupResult lookup_result;
    lookup_result.bitOffset = key.bit_offset;
    lookup_result.counts._bitLength = key.bit_length;
    return read_uncached_posting_list(lookup_result, true);
}

PostingListHandle FieldIndex::read_posting_list(const DictionaryLookupResult& lookup_result) const {
    auto file = _posting_file.get();
    if (file == nullptr || lookup_result.counts._bitLength == 0) {
        return {};
    }
    if (file->getMemoryMapped() || !_posting_list_cache_enabled) {
        return read_uncached_posting_list(lookup_result, false);
    }
    IPostingListCache::Key key;
    key.file_id = _file_id;
    key.bit_offset = lookup_result.bitOffset;
    key.bit_length = lookup_result.counts._bitLength;
    IPostingListCache::Context ctx(this);
    auto                       result = _posting_list_cache->read(key, ctx);
    if (!ctx.cache_miss) {
        CHECK(result._read_bytes != 0);
        _io_stats->add_cached_read_operation(result._read_bytes);
    }
    return result;
}

BitVectorDictionaryLookupResult FieldIndex::lookup_bit_vector(const DictionaryLookupResult& lookup_result) const {
    if (!_bit_vector_dict || !lookup_result.valid()) {
        return {};
    }
    return _bit_vector_dict->lookup(lookup_result.wordNum);
}

std::shared_ptr<const BitVector>
FieldIndex::read_uncached_bit_vector(BitVectorDictionaryLookupResult lookup_result) const {
    ReadStats read_stats;
    auto      result = _bit_vector_dict->read_bitvector(lookup_result, read_stats);
    CHECK(read_stats.read_bytes != 0);
    _io_stats->add_uncached_read_operation(read_stats.read_bytes);
    return result;
}

std::shared_ptr<const BitVector> FieldIndex::read(const IPostingListCache::BitVectorKey& key,
                                                  IPostingListCache::Context&            ctx) const {
    ctx.cache_miss = true;
    return read_uncached_bit_vector(key.lookup_result);
}

std::shared_ptr<const BitVector> FieldIndex::read_bit_vector(BitVectorDictionaryLookupResult lookup_result) const {
    if (!_bit_vector_dict || !lookup_result.valid()) {
        return {};
    }
    if (_bit_vector_dict->get_memory_mapped() || !_bitvector_cache_enabled) {
        return read_uncached_bit_vector(lookup_result);
    }
    IPostingListCache::BitVectorKey key;
    key.file_id = _file_id;
    key.lookup_result = lookup_result;
    IPostingListCache::Context ctx(this);
    auto                       result = _posting_list_cache->read(key, ctx);
    if (!ctx.cache_miss) {
        _io_stats->add_cached_read_operation(result->getFileBytes());
    }
    return result;
}

namespace {

// The advisor collects ranges for the whole query, so this limits the prefetch per query.
vespalib::alloc::WillNeedAdvisor::Budget query_budget(const TunePostingListPrefetch& tune) noexcept {
    return {tune.max_query_hints, tune.max_query_bytes};
}

// The number of bytes from buf that fit in one page aligned range of at most max_range_size bytes.
size_t first_hint_size(const void* buf, size_t max_range_size) noexcept {
    return max_range_size - (reinterpret_cast<uintptr_t>(buf) & (page_size - 1));
}

} // namespace

void FieldIndex::add_posting_list_prefetch(const DictionaryLookupResult& lookup_result,
                                           const PostingListHandle& handle, bool strict, double hit_rate,
                                           uint32_t docid_limit, vespalib::alloc::WillNeedAdvisor& advisor) const {
    // Data read with pread or from the posting list cache is already in memory.
    if (!_prefetch.tune.enabled || handle._mem == nullptr || handle._allocMem) {
        return;
    }
    auto range = get_posting_list_file_range(lookup_result);
    // The decoder reads a few bytes past the end of the posting list.
    size_t size = range.size() + ZcPosOccRandRead::decode_prefetch_size;
    if (range.start_offset < _prefetch.posting_file_size) {
        size = std::min(size, size_t(_prefetch.posting_file_size - range.start_offset));
    }
    size = prefetch_size(size, strict, hit_rate, docid_limit, _prefetch.tune, _prefetch.fault_read_size,
                         first_hint_size(handle._mem, _prefetch.max_range_size));
    advisor.add(handle._mem, size, _prefetch.max_range_size, query_budget(_prefetch.tune));
}

void FieldIndex::add_bit_vector_prefetch(BitVectorDictionaryLookupResult lookup_result, const BitVector& bit_vector,
                                         bool strict, double hit_rate, uint32_t docid_limit,
                                         vespalib::alloc::WillNeedAdvisor& advisor) const {
    // Bitvectors read with pread or from the bitvector cache are already in memory.
    if (!_prefetch.tune.enabled || !_bit_vector_dict || !_bit_vector_dict->get_memory_mapped()) {
        return;
    }
    size_t size = prefetch_size(get_bitvector_file_range(lookup_result).size(), strict, hit_rate, docid_limit,
                                _prefetch.tune, _prefetch.fault_read_size,
                                first_hint_size(bit_vector.getStart(), _prefetch.max_range_size));
    advisor.add(bit_vector.getStart(), size, _prefetch.max_range_size, query_budget(_prefetch.tune));
}

size_t FieldIndex::prefetch_size(size_t size, bool strict, double hit_rate, uint32_t docid_limit,
                                 const TunePostingListPrefetch& tune, size_t fault_read_size,
                                 size_t first_hint_size) noexcept {
    if (!strict && !tune.all_terms) {
        // The start of the data is always read when the iterator is set up. Each seek reads at
        // most one more fault unit.
        fault_read_size = std::max(fault_read_size, size_t(1));
        double expected_touched_units = 1.0 + hit_rate * docid_limit;
        double units = double((size + fault_read_size - 1) / fault_read_size);
        if (expected_touched_units < units) {
            size = std::min({size, fault_read_size, first_hint_size});
        }
    }
    if (tune.max_bytes != 0) {
        size = std::min(size, tune.max_bytes);
    }
    return size;
}

std::unique_ptr<search::queryeval::SearchIterator>
FieldIndex::create_iterator(const DictionaryLookupResult& lookup_result, const index::PostingListHandle& handle,
                            const search::fef::TermFieldMatchDataArray& tfmda) const {
    return _posting_file->createIterator(lookup_result, handle, tfmda);
}

index::FieldLengthInfo FieldIndex::get_field_length_info() const {
    return _posting_file->get_field_length_info();
}

FieldIndexStats FieldIndex::get_stats(bool clear_disk_io_stats) const {
    auto io_stats = _io_stats->read_and_maybe_clear(clear_disk_io_stats);
    return FieldIndexStats().size_on_disk(_size_on_disk).io_stats(io_stats);
}

} // namespace search::diskindex
