// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "simpleflush.h"

#include <algorithm>

#include <vespa/log/logf.h>
LOG_SETUP(".proton.server.simpleflush");

using proton::flushengine::FlushStrategyResult;

namespace proton {

namespace {

const std::string strategy_name("simple");

}

SimpleFlush::SimpleFlush() = default;

FlushStrategyResult SimpleFlush::getFlushTargets(const FlushContext::List& targetList,
                                                 const flushengine::TlsStatsMap&,
                                                 const flushengine::ActiveFlushStats&) const {
    FlushContext::List fv(targetList);
    std::sort(fv.begin(), fv.end(), CompareTarget());
    return FlushStrategyResult(std::move(fv), strategy_name, _id, false, strategy_name);
}

std::string SimpleFlush::name() const {
    return "simple_flush";
}

bool SimpleFlush::CompareTarget::compare(const IFlushTarget& lhs, const IFlushTarget& rhs) const {
    IFlushTarget::MemoryGain lhsMgain(lhs.getApproxMemoryGain());
    IFlushTarget::SerialNum  lhsSerial(lhs.getFlushedSerialNum());

    IFlushTarget::MemoryGain rhsMgain(rhs.getApproxMemoryGain());
    IFlushTarget::SerialNum  rhsSerial(rhs.getFlushedSerialNum());

    bool ret = lhsSerial < rhsSerial;
    LOGF(spam,
         "SimpleFlush::compare("
         "[name = '{}', before = {}, after = {}, serial = {}], "
         "[name = '{}', before = {}, after = {}, serial = {}]) => {}",
         lhs.getName(), lhsMgain.getBefore(), lhsMgain.getAfter(), lhsSerial, rhs.getName(), rhsMgain.getBefore(),
         rhsMgain.getAfter(), rhsSerial, ret);
    return ret;
}

} // namespace proton
