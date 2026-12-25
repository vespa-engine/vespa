// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
#pragma once

#include <vespa/searchcore/proton/common/doctypename.h>

#include <opentelemetry/trace/span.h>

#include <atomic>
#include <condition_variable>
#include <mutex>
#include <string>
#include <vector>

namespace proton {

/**
 * Track document db main state and validate that state transitions follow
 * legal edges.
 *
 * Note that SHUTDOWN state can be entered from almost any state.
 */

class DDBState {
public:
    enum class State {
        CONSTRUCT,
        LOAD,
        WAIT_FOR_REPLAY_LIMITER_TOKEN,
        REPLAY_TRANSACTION_LOG,
        REDO_REPROCESS,
        DOC_STORE_VALIDATION,
        APPLY_LIVE_CONFIG,
        REPROCESS,
        ONLINE,
        SHUTDOWN,
        DEAD
    };

    enum class ConfigState { OK, NEED_RESTART };

    using time_point = std::chrono::system_clock::time_point;

private:
    std::atomic<State>       _state;
    std::atomic<ConfigState> _configState;

    using Mutex = std::mutex;
    using Guard = std::lock_guard<Mutex>;
    using GuardLock = std::unique_lock<Mutex>;
    Mutex                   _lock; // protects state transition
    std::condition_variable _cond;

    std::atomic<time_point> _load_time;
    std::atomic<time_point> _wait_for_replay_limiter_token_time;
    std::atomic<time_point> _replay_time;
    std::atomic<time_point> _online_time;

    DocTypeName                                 _doc_type_name;
    std::shared_ptr<opentelemetry::trace::Span> _multistate_span; // Init states or shutdown states
    std::shared_ptr<opentelemetry::trace::Span> _state_span;

    static std::vector<std::string> _stateNames;
    static std::vector<std::string> _configStateNames;

    void end_multistate_span();
    void end_state_span();
    void set_state(State state);

public:
    DDBState(const DocTypeName& name);
    ~DDBState();

    /**
     * Try to enter LOAD state.  Fail and return false if document db is
     * being shut down.
     */
    bool enterLoadState();
    bool enter_wait_for_replay_limiter_token_state();
    bool enterReplayTransactionLogState();
    bool enterRedoReprocessState();
    bool enter_doc_store_validation_state();
    bool enterApplyLiveConfigState();
    bool enterReprocessState();
    bool enterOnlineState();
    void enterShutdownState();
    void enterDeadState();
    State getState() const noexcept { return _state.load(std::memory_order_acquire); }
    static std::string getStateString(State state);

    bool getClosed() const noexcept {
        State state(getState());
        return state >= State::SHUTDOWN;
    }

    bool getAllowReconfig() const noexcept {
        State state(getState());
        return state >= State::APPLY_LIVE_CONFIG && state < State::SHUTDOWN;
    }

    bool getAllowPrune() const noexcept {
        State state(getState());
        return state == State::ONLINE;
    }

    static bool getDelayedConfig(ConfigState state) noexcept { return state != ConfigState::OK; }

    bool getDelayedConfig() const noexcept {
        ConfigState state(getConfigState());
        return getDelayedConfig(state);
    }

    bool get_load_done() const noexcept {
        State state(getState());
        return state >= State::WAIT_FOR_REPLAY_LIMITER_TOKEN;
    }

    void clearDelayedConfig();
    ConfigState getConfigState() const noexcept { return _configState.load(std::memory_order_relaxed); }
    static std::string getConfigStateString(ConfigState configState);
    void setConfigState(ConfigState newConfigState);
    void waitForOnlineState();

    [[nodiscard]] time_point get_load_time() const noexcept { return _load_time; }

    [[nodiscard]] time_point get_wait_for_replay_limiter_token_time() const noexcept {
        return _wait_for_replay_limiter_token_time;
    }

    [[nodiscard]] time_point get_replay_time() const noexcept { return _replay_time; }

    [[nodiscard]] time_point get_online_time() const noexcept { return _online_time; }

    const std::shared_ptr<opentelemetry::trace::Span>& state_span() const noexcept { return _state_span; }
};

} // namespace proton
