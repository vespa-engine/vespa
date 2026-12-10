// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <memory>

namespace proton {

class ReplayLimiterToken;

/*
 * The callback interface for getting a replay limiter token from the replay limiter.
 */
class IReplayLimiterTokenReceiver {
public:
    virtual ~IReplayLimiterTokenReceiver() = default;
    virtual void receive_replay_limiter_token(std::shared_ptr<ReplayLimiterToken> token) noexcept = 0;
};

} // namespace proton
