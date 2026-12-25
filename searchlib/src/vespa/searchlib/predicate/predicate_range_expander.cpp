// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "predicate_range_expander.h"

#include <vespa/log/logf.h>
LOG_SETUP(".predicate_range_expander");

namespace search::predicate {

void PredicateRangeExpander::debugLog(std::string_view kind, std::string_view partition) {
    LOGF(debug, "Hashing {} {}", kind, partition);
}

} // namespace search::predicate
