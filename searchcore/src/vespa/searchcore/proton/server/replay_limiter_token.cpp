// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "replay_limiter_token.h"

#include "replay_limiter.h"

namespace proton {

ReplayLimiterToken::ReplayLimiterToken(std::shared_ptr<ReplayLimiter> replay_limiter)
    : _replay_limiter(std::move(replay_limiter)) {
}

ReplayLimiterToken::~ReplayLimiterToken() {
    _replay_limiter->token_destroyed();
}

} // namespace proton
