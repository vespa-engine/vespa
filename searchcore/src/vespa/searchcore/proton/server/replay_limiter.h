// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <deque>
#include <memory>
#include <mutex>

namespace proton {

class IReplayLimiterTokenReceiver;

/*
 * This class limits the number of concurrent document db transaction log replay states.
 */
class ReplayLimiter : public std::enable_shared_from_this<ReplayLimiter> {
    std::mutex                                             _mutex;
    uint32_t                                               _active;
    uint32_t                                               _limit;
    std::deque<std::weak_ptr<IReplayLimiterTokenReceiver>> _waiting;

    void check_queue(std::unique_lock<std::mutex> guard);

public:
    ReplayLimiter(uint32_t limit);
    ~ReplayLimiter();
    void token_destroyed();
    void get_token(std::weak_ptr<IReplayLimiterTokenReceiver> token_receiver);
};

} // namespace proton
