// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "summaryexceptions.h"

#include <vespa/fastos/file_interface.h>

#include <cerrno>
#include <format>

using vespalib::getLastErrorString;
using vespalib::IoException;

namespace search {

SummaryException::SummaryException(std::string_view msg, FastOS_FileInterface& file, std::string_view location)
    : IoException(std::format("{} : Failing file = '{}'. Reason given by OS = '{}'", msg, file.GetFileName(),
                              getLastErrorString()),
                  getErrorType(errno), location) {
}

} // namespace search
