// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
#include "parser_limits.h"

#include "parsing_failed_exception.h"

#include <format>

namespace document::select {

void throw_max_depth_exceeded_exception() {
    throw ParsingFailedException(
        std::format("expression is too deeply nested (max {} levels)", ParserLimits::MaxRecursionDepth));
}

} // namespace document::select
