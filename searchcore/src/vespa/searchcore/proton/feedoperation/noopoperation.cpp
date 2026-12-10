// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "noopoperation.h"

#include <format>

namespace proton {

NoopOperation::NoopOperation(SerialNum serialNum) : FeedOperation(FeedOperation::NOOP) {
    setSerialNum(serialNum);
}

std::string NoopOperation::toString() const {
    return std::format("Noop(serialNum={})", getSerialNum());
}

} // namespace proton
