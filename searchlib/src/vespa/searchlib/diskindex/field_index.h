// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "bitvectordictionary.h"
#include "i_posting_list_cache.h"
#include "zcposoccrandread.h"

#include <vespa/searchlib/common/tunefileinfo.h>
#include <vespa/searchlib/index/dictionary_lookup_result.h>
#include <vespa/searchlib/index/dictionaryfile.h>
#include <vespa/searchlib/index/field_length_info.h>
#include <vespa/searchlib/util/field_index_stats.h>

#include <atomic>
#include <mutex>
#include <string>

namespace search::queryeval {
class PostingListPrefetch;
struct PostingListPrefetchParams;
}

namespace search::diskindex {

/**
 * This class represents a field index that has a dictionary, posting list files and bit vector files.
 * Parts of the disk dictionary and all bit vector dictionaries are loaded into memory during setup.
 * All other files are just opened, ready for later access.
 */
class FieldIndex : public IPostingListCache::IPostingListFileBacking {
    using DiskPostingFile = index::PostingListFileRandRead;
    using DiskPostingFileReal = Zc4PosOccRandRead;
    using DiskPostingFileDynamicKReal = ZcPosOccRandRead;
    using PostingListFileRange = index::PostingListFileRange;

    class LockedFieldIndexIoStats {
        FieldIndexIoStats _stats;
        std::mutex        _mutex;

    public:
        LockedFieldIndexIoStats() noexcept;
        ~LockedFieldIndexIoStats();

        void add_uncached_read_operation(uint64_t bytes) {
            std::lock_guard guard(_mutex);
            _stats.add_uncached_read_operation(bytes);
        }
        void add_cached_read_operation(uint64_t bytes) {
            std::lock_guard guard(_mutex);
            _stats.add_cached_read_operation(bytes);
        }

        FieldIndexIoStats read_and_maybe_clear(bool clear_disk_io_stats) {
            std::lock_guard guard(_mutex);
            return _stats.read_and_maybe_clear(clear_disk_io_stats);
        }
    };

    // File and device properties used when prefetching, see add_posting_list_prefetch(). Whether to prefetch, and
    // how much, is decided per query.
    struct Prefetch {
        size_t   max_range_size = 0;    // max size of one MADV_WILLNEED range on the device
        size_t   fault_read_size = 0;   // bytes read by one page fault
        uint64_t posting_file_size = 0; // limits the decode prefetch padding at the end of file
    };

    std::shared_ptr<DiskPostingFile>               _posting_file;
    std::shared_ptr<BitVectorDictionary>           _bit_vector_dict;
    std::unique_ptr<index::DictionaryFileRandRead> _dict;
    uint64_t                                       _file_id;
    uint64_t                                       _size_on_disk;
    std::shared_ptr<LockedFieldIndexIoStats>       _io_stats;
    std::shared_ptr<IPostingListCache>             _posting_list_cache;
    bool                                           _posting_list_cache_enabled;
    bool                                           _bitvector_cache_enabled;
    static std::atomic<uint64_t>                   _file_id_source;
    uint32_t                                       _field_id;
    common::CreateAndFreezeTimes                   _create_and_freeze_times;
    Prefetch                                       _prefetch;

    static uint64_t get_next_file_id() noexcept { return _file_id_source.fetch_add(1) + 1; }

public:
    FieldIndex();
    FieldIndex(uint32_t field_id, std::shared_ptr<IPostingListCache> posting_list_cache);
    FieldIndex(const FieldIndex& rhs) = delete;
    FieldIndex(FieldIndex&& rhs);
    ~FieldIndex();
    static uint64_t calculate_size_on_disk(const std::string& dir, const std::vector<std::string>& file_names);
    static uint64_t calculate_field_index_size_on_disk(const std::string& field_dir);
    bool open_dictionary(const std::string& field_dir, const TuneFileSearch& tune_file_search);
    bool open(const std::string& field_dir, const TuneFileSearch& tune_file_search);
    void reuse_files(const FieldIndex& rhs);
    index::DictionaryLookupResult lookup(std::string_view word) const;
    index::PostingListHandle read_uncached_posting_list(const search::index::DictionaryLookupResult& lookup_result,
                                                        bool                                         trim) const;
    index::PostingListHandle read(const IPostingListCache::Key& key, IPostingListCache::Context& ctx) const override;
    index::PostingListHandle read_posting_list(const search::index::DictionaryLookupResult& lookup_result) const;
    PostingListFileRange
    get_posting_list_file_range(const search::index::DictionaryLookupResult& lookup_result) const {
        return _posting_file->get_posting_list_file_range(lookup_result);
    }
    index::BitVectorDictionaryLookupResult
    lookup_bit_vector(const search::index::DictionaryLookupResult& lookup_result) const;
    std::shared_ptr<const BitVector>
    read_uncached_bit_vector(index::BitVectorDictionaryLookupResult lookup_result) const;
    std::shared_ptr<const BitVector> read(const IPostingListCache::BitVectorKey& key,
                                          IPostingListCache::Context&            ctx) const override;
    std::shared_ptr<const BitVector> read_bit_vector(index::BitVectorDictionaryLookupResult lookup_result) const;
    PostingListFileRange get_bitvector_file_range(index::BitVectorDictionaryLookupResult lookup_result) const {
        return _bit_vector_dict->get_bitvector_file_range(lookup_result);
    }
    /*
     * Add the memory mapped data of a posting list or bitvector read by read_posting_list() or
     * read_bit_vector() to the ranges to prefetch. Data that is not memory mapped is
     * already in memory and is not added.
     *
     * See prefetch_size() for how much is prefetched.
     */
    void add_posting_list_prefetch(const search::index::DictionaryLookupResult& lookup_result,
                                   const index::PostingListHandle& handle, bool strict, double hit_rate,
                                   uint32_t docid_limit, queryeval::PostingListPrefetch& prefetch) const;
    /*
     * The number of bytes to prefetch of posting list or bitvector data of the given size.
     *
     * A strict term reads all of its data. A non-strict term is only seeked to the documents
     * matched by the terms before it (hit_rate is the expected fraction of the docid space seeked),
     * but always reads the start of its data when its iterator is set up. Counted in units of what
     * one page fault reads (fault_read_size: one page, or the readahead window unless
     * search.mmap.advise is RANDOM), a non-strict term is expected to touch 1 + hit_rate * docid_limit
     * units. If that covers all of its data, all of it is prefetched, otherwise only the first unit.
     * The first unit is cut to first_hint_size, the number of bytes from the start of the data that fit in
     * one MADV_WILLNEED range. Data rarely starts on a page boundary, so a whole unit could otherwise
     * need an extra range (and disk read) for its last page.
     * The result is limited by params.max_bytes.
     */
    static size_t prefetch_size(size_t size, bool strict, double hit_rate, uint32_t docid_limit,
                                const queryeval::PostingListPrefetchParams& params, size_t fault_read_size,
                                size_t first_hint_size) noexcept;
    void add_bit_vector_prefetch(index::BitVectorDictionaryLookupResult lookup_result, const BitVector& bit_vector,
                                 bool strict, double hit_rate, uint32_t docid_limit,
                                 queryeval::PostingListPrefetch& prefetch) const;
    std::unique_ptr<search::queryeval::SearchIterator>
    create_iterator(const search::index::DictionaryLookupResult& lookup_result,
                    const index::PostingListHandle& handle, const search::fef::TermFieldMatchDataArray& tfmda) const;
    index::FieldLengthInfo get_field_length_info() const;

    index::DictionaryFileRandRead* get_dictionary() noexcept { return _dict.get(); }
    FieldIndexStats get_stats(bool clear_disk_io_stats) const;
    uint64_t get_file_id() const noexcept { return _file_id; }
    uint32_t get_field_id() const noexcept { return _field_id; }
    bool is_posting_list_cache_enabled() const noexcept { return _posting_list_cache_enabled; }
    [[nodiscard]] const common::CreateAndFreezeTimes& create_and_freeze_times() const noexcept {
        return _create_and_freeze_times;
    }
};

} // namespace search::diskindex
