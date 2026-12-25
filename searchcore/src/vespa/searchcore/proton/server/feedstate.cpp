// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "feedstate.h"

#include <vespa/searchcore/proton/feedoperation/feedoperation.h>
#include <vespa/vespalib/util/exceptions.h>

#include <format>

using vespalib::IllegalStateException;

namespace proton {

void FeedState::throwExceptionInReceive(const std::string& docType, uint64_t serialRangeFrom, uint64_t serialRangeTo,
                                        size_t packetSize) {
    throw IllegalStateException(std::format("We should not receive any packets from"
                                            " the transaction log when in '{}' feed state:"
                                            " doctype({}),"
                                            " packetSerialRange({},{}),"
                                            " packetSize({})",
                                            getName(), docType, serialRangeFrom, serialRangeTo, packetSize));
}

void FeedState::throwExceptionInHandleOperation(const std::string& docType, const FeedOperation& op) {
    throw IllegalStateException(std::format("We should not receive any feed operations"
                                            " when in '{}' feed state:"
                                            " doctype({}),"
                                            " serial({})",
                                            getName(), docType, op.getSerialNum()));
}

std::string FeedState::getName() const {
    switch (_type) {
    case NORMAL:
        return "NORMAL";
    case REPLAY_TRANSACTION_LOG:
        return "REPLAY_TRANSACTION_LOG";
    case INIT:
        return "INIT";
    }
    return "Unknown";
}

} // namespace proton
