// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <memory>

namespace proton {

class ReplayLimiter;

/*
 * Token to be held when doing transaction log replay for a document db.
 */
class ReplayLimiterToken {
    std::shared_ptr<ReplayLimiter> _replay_limiter;

public:
    ReplayLimiterToken(std::shared_ptr<ReplayLimiter> replay_limiter);
    ~ReplayLimiterToken();
};

} // namespace proton
