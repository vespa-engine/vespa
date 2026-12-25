// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "set_flush_strategy_rpc_handler.h"

#include "detached_rpc_requests_owner.h"

#include <vespa/check_require.h>

#include <algorithm>

#include <vespa/log/logf.h>
LOG_SETUP(".proton.server.set_flush_strategy_rpc_handler");

using proton::flushengine::FlushStrategyIdListener;
using proton::flushengine::FlushStrategyIdNotifier;

namespace proton {

SetFlushStrategyRpcHandler::SetFlushStrategyRpcHandler(std::shared_ptr<DetachedRpcRequestsOwner> owner,
                                                       vespalib::ref_counted<FRT_RPCRequest>     req,
                                                       std::shared_ptr<FlushStrategyIdNotifier>  notifier,
                                                       FNET_Scheduler* scheduler, uint32_t wait_strategy_id,
                                                       std::chrono::steady_clock::duration timeout)
    : DetachedRpcRequest(std::move(owner), std::move(req)),
      FlushStrategyIdListener(std::move(notifier)),
      FNET_Task(scheduler),
      _ticks(0),
      _wait_strategy_id(wait_strategy_id),
      _strategy_id(0),
      _completed(Completed::started),
      _start_time(std::chrono::steady_clock::now()),
      _timeout(timeout) {
    LOGF(debug, "SetFlushStrategyHandler::SetFlushStrategyHandler, timeout={}",
         duration_cast<std::chrono::duration<double>>(_timeout).count());
}

SetFlushStrategyRpcHandler::~SetFlushStrategyRpcHandler() = default;

bool SetFlushStrategyRpcHandler::set_complete(uint8_t value) noexcept {
    uint8_t expected = Completed::started;
    return _completed.compare_exchange_strong(expected, value);
}

void SetFlushStrategyRpcHandler::setup() {
    auto self = shared_from_this();
    if (_wait_strategy_id == 0 && set_complete(Completed::missing_wait_strategy_id)) {
        make_result();
        _req.internal_detach()->Return(); // handover
        return;
    }
    if (add_to_owner(self)) {
        if (add_to_notifier(self)) {
            ScheduleNow();
        } else if (set_complete(Completed::lost_notifier)) {
            remove_from_owner(self);
            // Notifier is gone, rpc server should be gone too, do nothing
        }
    } else if (set_complete(Completed::lost_owner)) {
        // RPC server is gone, do nothing
    }
}

std::future<void> SetFlushStrategyRpcHandler::owner_aborted() {
    auto self = shared_from_this();
    CHECK(self);
    LOGF(debug, "PrepareRestart2Handler::owner_aborted");
    auto future = _promise.get_future();
    if (set_complete(Completed::owner_aborted)) {
        Kill();
        // Currently in progress of being removed from owner, cf. DetachedRpcRequestsOwner::close
        remove_from_notifier(self);
    }
    return future;
}

void SetFlushStrategyRpcHandler::set_strategy_id(uint32_t strategy_id) {
    auto self = shared_from_this();
    CHECK(self);
    {
        std::lock_guard guard(_lock);
        LOGF(debug, "PrepareRestart2Handler::set_strategy_id({}), _strategy_id={}, _wait_strategy_id={}", strategy_id,
             _strategy_id, _wait_strategy_id);
        if (strategy_id <= _strategy_id) {
            return;
        }
        _strategy_id = strategy_id;
        if (_strategy_id <= _wait_strategy_id) {
            return;
        }
    }
    if (set_complete(Completed::done)) {
        LOGF(debug, "PrepareRestart2Handler::set_strategy_id({}) completed request", strategy_id);
        make_result();
        _req.internal_detach()->Return(); // handover
        Kill();
        remove_from_owner(self);
        remove_from_notifier(self);
    }
}

void SetFlushStrategyRpcHandler::notifier_closed() {
    auto self = shared_from_this();
    CHECK(self);
    LOGF(debug, "PrepareRestart2Handler::notifier_close");
    if (set_complete(Completed::notifier_closed)) {
        Kill();
        remove_from_owner(self);
        // Already removed from notifier.
    }
}

void SetFlushStrategyRpcHandler::PerformTask() {
    auto self = shared_from_this();
    CHECK(self);
    auto   now = std::chrono::steady_clock::now();
    auto   elapsed = now - _start_time;
    double elapsed_s = duration_cast<std::chrono::duration<double>>(elapsed).count();
    double timeout_s = duration_cast<std::chrono::duration<double>>(_timeout).count();
    double time_left = timeout_s - elapsed_s;
    ++_ticks;
    LOGF(debug, "PrepareRestart2Handler::PerformTask, _ticks={}, elapsed={}, timeout={}", _ticks, elapsed_s,
         timeout_s);
    if (time_left <= 0.0) {
        if (set_complete(Completed::timeout)) {
            LOGF(debug, "PrepareRestart2Handler::PerformTask, _ticks={}, elapsed={} considered a timeout", _ticks,
                 elapsed_s);
            make_result();
            _req.internal_detach()->Return(); // handover
            // No reschedule
            remove_from_owner(self);
            remove_from_notifier(self);
        }
    } else if (_conn->GetState() >= FNET_Connection::State::FNET_CLOSING) {
        if (set_complete(Completed::lost_conn)) {
            LOGF(debug, "PrepareRestart2Handler::PerformTask, _ticks={} elapsed={} lost connection", _ticks,
                 elapsed_s);
            // No reschedule
            remove_from_owner(self);
            remove_from_notifier(self);
        }
    } else if (_completed.load(std::memory_order_acquire) == Completed::started) {
        Schedule(std::min(10.0, time_left)); // Schedule new task in 10 second or earlier if less time left
    }
}

} // namespace proton
