// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/searchlib/queryeval/posting_list_prefetch.h>

#include <atomic>
#include <memory>

namespace proton::matching {

/**
 * Holds the current posting list prefetch parameters for the node. They can be replaced while queries
 * are being served.
 *
 * Each query should call get() once and use that snapshot, so that it sees a consistent set of
 * parameters. Changes take effect for queries started after set() was called.
 *
 * There is no mutex, but std::atomic<std::shared_ptr> is not lock-free in libstdc++: get() briefly
 * spins on a bit in the pointer while copying it.
 **/
class PostingListPrefetchSettings {
    using Params = search::queryeval::PostingListPrefetchParams;
    std::atomic<std::shared_ptr<const Params>> _params;

public:
    PostingListPrefetchSettings() : _params(std::make_shared<const Params>()) {}
    void set(const Params& params) {
        _params.store(std::make_shared<const Params>(params), std::memory_order_release);
    }
    // Never returns nullptr.
    [[nodiscard]] std::shared_ptr<const Params> get() const noexcept {
        return _params.load(std::memory_order_acquire);
    }
};

} // namespace proton::matching
