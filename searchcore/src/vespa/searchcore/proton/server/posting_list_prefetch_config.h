// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/config-proton.h>
#include <vespa/searchlib/queryeval/posting_list_prefetch.h>

namespace proton {

/**
 * Make the posting list prefetch parameters from the search.mmap.prefetch config.
 */
search::queryeval::PostingListPrefetchParams
make_posting_list_prefetch_params(const vespa::config::search::core::ProtonConfig& config);

} // namespace proton
