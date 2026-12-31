// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "posting_list_prefetch_config.h"

#include <algorithm>

namespace proton {

search::queryeval::PostingListPrefetchParams
make_posting_list_prefetch_params(const vespa::config::search::core::ProtonConfig& config) {
    const auto&                                  prefetch = config.search.mmap.prefetch;
    search::queryeval::PostingListPrefetchParams params;
    params.enabled = prefetch.enabled;
    params.max_bytes = std::max(prefetch.maxbytes, int64_t(0));
    params.max_query_hints = std::max(prefetch.maxhintsperquery, 0);
    params.max_query_bytes = std::max(prefetch.maxbytesperquery, int64_t(0));
    return params;
}

} // namespace proton
