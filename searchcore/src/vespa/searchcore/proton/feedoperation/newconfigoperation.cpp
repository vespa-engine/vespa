// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "newconfigoperation.h"

#include <format>

using document::DocumentTypeRepo;

namespace proton {

NewConfigOperation::NewConfigOperation(SerialNum serialNum, IStreamHandler& streamHandler)
    : FeedOperation(FeedOperation::NEW_CONFIG), _streamHandler(streamHandler) {
    setSerialNum(serialNum);
}

void NewConfigOperation::serialize(vespalib::nbostream& os) const {
    _streamHandler.serializeConfig(getSerialNum(), os);
}

void NewConfigOperation::deserialize(vespalib::nbostream& is, const DocumentTypeRepo&) {
    _streamHandler.deserializeConfig(getSerialNum(), is);
}

std::string NewConfigOperation::toString() const {
    return std::format("NewConfig(serialNum={})", getSerialNum());
}

} // namespace proton
