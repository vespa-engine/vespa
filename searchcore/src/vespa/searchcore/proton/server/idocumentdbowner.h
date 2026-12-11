// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <cstdint>
#include <memory>

namespace vespalib {
class SharedOperationThrottler;
}

namespace proton {

class IDocumentDBReferenceRegistry;
class MaintenanceJobTokenSource;
class ReplayLimiter;

namespace matching {
class SessionManager;
}

class IDocumentDBOwner {
public:
    using SessionManager = matching::SessionManager;
    virtual ~IDocumentDBOwner();

    virtual bool isInitializing() const = 0;
    virtual uint32_t getDistributionKey() const = 0;
    virtual uint32_t getNumThreadsPerSearch() const = 0;
    virtual SessionManager& session_manager() = 0;
    virtual std::shared_ptr<MaintenanceJobTokenSource> get_lid_space_compaction_job_token_source() = 0;
    // Throttler for single feed operations, e.g. put, remove, update
    virtual std::shared_ptr<vespalib::SharedOperationThrottler> shared_replay_throttler() const = 0;
    // Limiter for how many document dbs can perform replay at the same time
    [[nodiscard]] virtual std::shared_ptr<ReplayLimiter> replay_limiter() const noexcept = 0;
    virtual std::shared_ptr<IDocumentDBReferenceRegistry> getDocumentDBReferenceRegistry() const = 0;
};

} // namespace proton
