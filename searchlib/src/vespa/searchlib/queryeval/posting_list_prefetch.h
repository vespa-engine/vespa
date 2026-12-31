// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/vespalib/util/will_need_advisor.h>

#include <cstddef>

namespace search::queryeval {

/**
 * Controls prefetching (madvise(MADV_WILLNEED)) of memory mapped disk index posting lists and
 * bitvectors before matching, see diskindex::FieldIndex::add_posting_list_prefetch().
 *
 * The parameters are chosen per query and are independent of how the index files were opened, so they
 * can be changed while the indexes are in use.
 */
struct PostingListPrefetchParams {
    bool   enabled = false;
    size_t max_bytes = 0;                      // max bytes per posting list or bitvector, 0 means no limit
    size_t max_query_hints = 128;              // max ranges (disk reads) hinted per query, 0 means no limit
    size_t max_query_bytes = 16 * 1024 * 1024; // max bytes prefetched per query, 0 means no limit
    bool   all_terms = false; // prefetch all data of non-strict terms expected to touch only parts of it
    bool operator==(const PostingListPrefetchParams& rhs) const noexcept = default;
};

/**
 * Collects the memory ranges to prefetch for a single query while Blueprint::fetchPostings() visits
 * the blueprint tree, within the limits given by the parameters.
 */
class PostingListPrefetch {
    const PostingListPrefetchParams  _params;
    vespalib::alloc::WillNeedAdvisor _advisor;

public:
    explicit PostingListPrefetch(const PostingListPrefetchParams& params_in) : _params(params_in), _advisor() {}
    const PostingListPrefetchParams& params() const noexcept { return _params; }
    const vespalib::alloc::WillNeedAdvisor& advisor() const noexcept { return _advisor; }
    void add(const void* buf, size_t size, size_t max_range_size) {
        _advisor.add(buf, size, max_range_size, {_params.max_query_hints, _params.max_query_bytes});
    }
    // Start reading the collected ranges.
    vespalib::alloc::WillNeedAdvisor::Result advise() { return _advisor.advise(); }
};

} // namespace search::queryeval
