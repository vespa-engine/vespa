// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "ddbstate.h"

#include <vespa/check_require.h>
#include <vespa/opentelemetry/span_attribute_names.h>
#include <vespa/searchcorespi/common/tracing.h>

#include <vespa/log/logf.h>

LOG_SETUP(".proton.server.ddbstate");

using opentelemetry::trace::SpanKind;
using opentelemetry::trace::StartSpanOptions;
using searchcorespi::common::get_tracer;

namespace proton {

std::vector<std::string> DDBState::_stateNames = {
    "CONSTRUCT",
    "LOAD",
    "WAIT_FOR_REPLAY_LIMITER_TOKEN",
    "REPLAY_TRANSACTION_LOG",
    "REDO_REPROCESS",
    "DOC_STORE_VALIDATION",
    "APPLY_LIVE_CONFIG",
    "REPROCESS",
    "ONLINE",
    "SHUTDOWN",
    "DEAD",
};

std::vector<std::string> DDBState::_configStateNames = {"OK", "NEED_RESTART"};

DDBState::DDBState(const DocTypeName& doc_type_name)
    : _state(State::CONSTRUCT),
      _configState(ConfigState::OK),
      _lock(),
      _cond(),
      _load_time(),
      _wait_for_replay_limiter_token_time(),
      _replay_time(),
      _online_time(),
      _doc_type_name(doc_type_name),
      _multistate_span(),
      _state_span() {
}

DDBState::~DDBState() = default;

void DDBState::end_multistate_span() {
    if (_multistate_span) {
        _multistate_span->End();
        _multistate_span.reset();
    }
}

void DDBState::end_state_span() {
    if (_state_span) {
        _state_span->End();
        _state_span.reset();
    }
}

void DDBState::set_state(State state) {
    auto old_state = getState();
    if (state == old_state) {
        return;
    }
    end_state_span();
    _state.store(state, std::memory_order_release);
    LOGF(info, "Switched document type {} ddb state from {} to {}", _doc_type_name.getName(),
         getStateString(old_state), getStateString(state));
    if (!_multistate_span) {
        return;
    }
    auto             tracer = get_tracer();
    StartSpanOptions options;
    options.kind = SpanKind::kInternal;
    options.parent = _multistate_span->GetContext();
    _state_span =
        tracer->StartSpan(std::format("ddb state {}", getStateString(state)),
                          {{vespa_opentelemetry::span_attribute_names::document_type, _doc_type_name.getName()},
                           {vespa_opentelemetry::span_attribute_names::ddb_prev_state, getStateString(old_state)}},
                          options);
}

bool DDBState::enterLoadState() {
    Guard guard(_lock);
    if (getClosed()) {
        return false;
    }
    CHECK(getState() == State::CONSTRUCT);
    auto             tracer = get_tracer();
    auto             parent_span = tracer->GetCurrentSpan();
    StartSpanOptions options;
    options.kind = SpanKind::kInternal;
    options.parent = parent_span->GetContext();
    _multistate_span = tracer->StartSpan(
        "ddb multistate init", {{vespa_opentelemetry::span_attribute_names::document_type, _doc_type_name.getName()}},
        options);
    _load_time = std::chrono::system_clock::now();
    set_state(State::LOAD);
    return true;
}

bool DDBState::enter_wait_for_replay_limiter_token_state() {
    Guard guard(_lock);
    if (getClosed()) {
        return false;
    }
    CHECK(getState() == State::LOAD);
    _wait_for_replay_limiter_token_time = std::chrono::system_clock::now();
    set_state(State::WAIT_FOR_REPLAY_LIMITER_TOKEN);
    return true;
}

bool DDBState::enterReplayTransactionLogState() {
    Guard guard(_lock);
    if (getClosed()) {
        return false;
    }
    CHECK(getState() == State::WAIT_FOR_REPLAY_LIMITER_TOKEN);
    _replay_time = std::chrono::system_clock::now();
    set_state(State::REPLAY_TRANSACTION_LOG);
    return true;
}

bool DDBState::enterRedoReprocessState() {
    Guard guard(_lock);
    if (getClosed()) {
        return false;
    }
    CHECK(getState() == State::REPLAY_TRANSACTION_LOG);
    set_state(State::REDO_REPROCESS);
    return true;
}

bool DDBState::enter_doc_store_validation_state() {
    Guard guard(_lock);
    if (getClosed()) {
        return false;
    }
    State state(getState());
    CHECK(state == State::REPLAY_TRANSACTION_LOG || state == State::REDO_REPROCESS);
    set_state(State::DOC_STORE_VALIDATION);
    return true;
}

bool DDBState::enterApplyLiveConfigState() {
    Guard guard(_lock);
    if (getClosed()) {
        return false;
    }
    State state(getState());
    CHECK(state == State::REPLAY_TRANSACTION_LOG || state == State::REDO_REPROCESS ||
          state == State::DOC_STORE_VALIDATION);
    set_state(State::APPLY_LIVE_CONFIG);
    return true;
}

bool DDBState::enterReprocessState() {
    Guard guard(_lock);
    if (getClosed()) {
        return false;
    }
    CHECK(getState() == State::APPLY_LIVE_CONFIG);
    set_state(State::REPROCESS);
    return true;
}

bool DDBState::enterOnlineState() {
    Guard guard(_lock);
    if (getClosed()) {
        return false;
    }
    CHECK(getState() == State::REPROCESS);
    _online_time = std::chrono::system_clock::now();
    set_state(State::ONLINE);
    end_state_span();
    end_multistate_span();
    _cond.notify_all();
    return true;
}

void DDBState::enterShutdownState() {
    Guard guard(_lock);
    // Shutdown can be initiated before online state was reached
    if (getClosed()) {
        return;
    }
    auto             tracer = get_tracer();
    auto             parent_span = tracer->GetCurrentSpan();
    StartSpanOptions options;
    options.kind = SpanKind::kInternal;
    options.parent = parent_span->GetContext();
    _multistate_span = tracer->StartSpan(
        "ddb multistate shutdown",
        {{vespa_opentelemetry::span_attribute_names::document_type, _doc_type_name.getName()}}, options);
    set_state(State::SHUTDOWN);
    _cond.notify_all();
}

void DDBState::enterDeadState() {
    Guard guard(_lock);
    if (getState() == State::DEAD) {
        return;
    }
    CHECK(getState() == State::SHUTDOWN);
    set_state(State::DEAD);
    end_state_span();
    end_multistate_span();
    _cond.notify_all();
}

void DDBState::setConfigState(ConfigState newConfigState) {
    Guard guard(_lock);
    _configState.store(newConfigState, std::memory_order_relaxed);
}

void DDBState::clearDelayedConfig() {
    setConfigState(ConfigState::OK);
}

std::string DDBState::getStateString(State state) {
    return _stateNames[static_cast<unsigned int>(state)];
}

std::string DDBState::getConfigStateString(ConfigState configState) {
    return _configStateNames[static_cast<unsigned int>(configState)];
}

void DDBState::waitForOnlineState() {
    GuardLock lk(_lock);
    _cond.wait(lk, [this] { return this->getState() >= State::ONLINE; });
}

} // namespace proton
