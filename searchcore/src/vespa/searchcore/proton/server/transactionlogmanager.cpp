// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "transactionlogmanager.h"

#include "configstore.h"

#include <vespa/check_require.h>
#include <vespa/searchcore/proton/common/eventlogger.h>
#include <vespa/searchcore/proton/common/memory_usage_logger.h>
#include <vespa/searchlib/transactionlog/translogclient.h>
#include <vespa/vespalib/util/exceptions.h>

#include <format>

#include <vespa/log/log.h>
LOG_SETUP(".proton.server.transactionlogmanager");

using search::transactionlog::client::Session;
using search::transactionlog::client::TransLogClient;
using vespalib::IllegalStateException;

namespace proton {

void TransactionLogManager::doLogReplayComplete(const std::string& domainName, vespalib::duration elapsedTime) const {
    EventLogger::transactionLogReplayComplete(domainName, elapsedTime);
}

TransactionLogManager::TransactionLogManager(FNET_Transport& transport, const std::string& tlsSpec,
                                             const std::string& domainName)
    : TransactionLogManagerBase(transport, tlsSpec, domainName), _visitor() {
}

TransactionLogManager::~TransactionLogManager() = default;

void TransactionLogManager::init(SerialNum oldestConfigSerial, SerialNum& prunedSerialNum,
                                 SerialNum& replay_end_serial_num) {
    StatusResult res = TransactionLogManagerBase::init();
    prunedSerialNum = res.serialBegin > 0 ? (res.serialBegin - 1) : 0;
    replay_end_serial_num = res.serialEnd;
    if (oldestConfigSerial != 0) {
        prunedSerialNum = std::max(prunedSerialNum, oldestConfigSerial);
    }
}

namespace {

void getStatus(Session& session, search::SerialNum& serialBegin, search::SerialNum& serialEnd, size_t& count) {
    if (!session.status(serialBegin, serialEnd, count)) {
        throw IllegalStateException(std::format("Could not get status from session with"
                                                " domain '{}' on TLS '{}'",
                                                session.getDomain(), session.getTLC().getRPCTarget()));
    }
}

void getStatus(TransLogClient& client, const std::string& domainName, search::SerialNum& serialBegin,
               search::SerialNum& serialEnd, size_t& count) {
    std::unique_ptr<Session> session = client.open(domainName);
    if (!session) {
        throw IllegalStateException(
            std::format("Could not open session with domain '{}' on TLS '{}'", domainName, client.getRPCTarget()));
    }
    getStatus(*session, serialBegin, serialEnd, count);
}

} // namespace

void TransactionLogManager::prepareReplay(TransLogClient& client, const std::string& domainName,
                                          SerialNum flushedIndexMgrSerial, SerialNum flushedSummaryMgrSerial,
                                          ConfigStore& config_store) {
    SerialNum oldestConfigSerial = config_store.getOldestSerialNum();
    SerialNum from = flushedIndexMgrSerial;
    SerialNum to = flushedSummaryMgrSerial;
    CHECK(oldestConfigSerial != 0);
    from = std::max(from, oldestConfigSerial);
    if (from < to) {
        SerialNum serialBegin = 0;
        SerialNum serialEnd = 0;
        size_t    count = 0;
        getStatus(client, domainName, serialBegin, serialEnd, count);
        SerialNum prunedToken = serialBegin > 0 ? (serialBegin - 1) : 0;
        from = std::max(from, prunedToken);
        if (serialEnd < flushedSummaryMgrSerial) {
            throw IllegalStateException(
                std::format("SummaryStore '{}' is more recent than transactionlog '{}'. Immpossible !!",
                            flushedSummaryMgrSerial, serialEnd));
        }
        if (serialEnd < flushedIndexMgrSerial) {
            throw IllegalStateException(
                std::format("IndexStore '{}' is more recent than transactionlog '{}'. Immpossible !!",
                            flushedIndexMgrSerial, serialEnd));
        }
    }
}

std::shared_ptr<TlsReplayProgress> TransactionLogManager::make_replay_progress(SerialNum first, SerialNum last) {
    return std::make_unique<TlsReplayProgress>(getDomainName(), first, last);
}

void TransactionLogManager::startReplay(SerialNum first, SerialNum syncToken, Callback& callback) {
    CHECK(!_visitor);
    _visitor = createTlcVisitor(callback);
    if (!_visitor) {
        throw IllegalStateException(std::format("Could not create visitor for replaying domain '{}' on TLS '{}'",
                                                getDomainName(), getRpcTarget()));
    }
    TransactionLogManagerBase::internalStartReplay();

    if (LOG_WOULD_LOG(event)) {
        EventLogger::transactionLogReplayStart(getDomainName(), first, syncToken);
        MemoryUsageLogger::log("start replay transactionlog", getDomainName() + "[" + std::to_string(first) + ", " +
                                                                  std::to_string(syncToken) + ")");
    }
    if (!_visitor->visit(first, syncToken)) {
        throw IllegalStateException(
            std::format("Could not start visitor for replaying domain '{}<{}, {}]' on TLS '{}'", getDomainName(),
                        first, syncToken, getRpcTarget()));
    }
}

void TransactionLogManager::replayDone() {
    CHECK(_visitor);
    LOG(debug, "Transaction log replayed for domain '%s'", getDomainName().c_str());
    changeReplayDone();
    LOG(debug, "Broadcasted replay done for domain '%s'", getDomainName().c_str());
    if (LOG_WOULD_LOG(event)) {
        logReplayComplete();
    }
    _visitor.reset();
}

} // namespace proton
