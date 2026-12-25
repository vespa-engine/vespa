// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "memory_usage_logger.h"

#include <vespa/vespalib/util/process_memory_stats.h>

#include <vespa/log/logf.h>
LOG_SETUP(".proton.common.memory_usage_logger");

namespace proton {

void MemoryUsageLogger::log(const std::string& step, const std::string& label) {
    if (LOG_WOULD_LOG(debug)) {
        auto stats = vespalib::ProcessMemoryStats::create(0.01);
        LOGF(debug, "Memory usage for {} {}: {}", step, label, stats.getAnonymousRss());
    }
}

} // namespace proton
