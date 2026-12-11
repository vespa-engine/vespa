// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "replay_limiter.h"

#include "i_replay_limiter_token_receiver.h"
#include "replay_limiter_token.h"

#include <vespa/check_require.h>

namespace proton {

ReplayLimiter::ReplayLimiter(uint32_t limit) : _mutex(), _active(0), _limit(limit), _waiting() {
    CHECK(_limit > 0u);
}

ReplayLimiter::~ReplayLimiter() {
    CHECK(_active == 0u);
};

void ReplayLimiter::check_queue(std::unique_lock<std::mutex> guard) {
    while (_active < _limit && !_waiting.empty()) {
        auto receiver = _waiting.front().lock();
        _waiting.pop_front();
        if (receiver) {
            ++_active;
            guard.unlock();
            receiver->receive_replay_limiter_token(std::make_shared<ReplayLimiterToken>(shared_from_this()));
            guard.lock();
        }
    }
}

void ReplayLimiter::token_destroyed() {
    std::unique_lock guard(_mutex);
    CHECK(_active > 0);
    --_active;
    check_queue(std::move(guard));
}

void ReplayLimiter::async_acquire_token(std::weak_ptr<IReplayLimiterTokenReceiver> token_receiver) {
    std::unique_lock guard(_mutex);
    _waiting.push_back(std::move(token_receiver));
    check_queue(std::move(guard));
}

} // namespace proton
