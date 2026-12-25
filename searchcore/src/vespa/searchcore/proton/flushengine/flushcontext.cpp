// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "flushcontext.h"

#include <vespa/log/logf.h>
LOG_SETUP(".proton.flushengine.flushcontext");

namespace proton {

FlushContext::FlushContext(const IFlushHandler::SP& handler, const IFlushTarget::SP& target,
                           search::SerialNum lastSerial)
    : _name(createName(*handler, *target)), _handler(handler), _target(target), _task(), _lastSerial(lastSerial) {
}

std::string FlushContext::createName(const IFlushHandler& handler, const IFlushTarget& target) {
    return create_name(handler.getName(), target.getName());
}

std::string FlushContext::create_name(const std::string& handler_name, const std::string& target_name) {
    return (handler_name + "." + target_name);
}

FlushContext::~FlushContext() {
    if (_task) {
        LOGF(warning, "Unexecuted flush task for '{}' destroyed.", _name);
    }
}

bool FlushContext::initFlush(std::shared_ptr<search::IFlushToken> flush_token) {
    LOGF(debug, "Attempting to flush '{}'.", _name);
    _task = _target->initFlush(std::max(_handler->getCurrentSerialNumber(), _lastSerial), std::move(flush_token));
    if (!_task) {
        LOGF(debug, "Target refused to init flush.");
        return false;
    }
    return true;
}

} // namespace proton
