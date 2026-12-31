// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "documentdb.h"

#include "bootstrapconfig.h"
#include "combiningfeedview.h"
#include "document_db_initialization_status.h"
#include "document_db_reconfig.h"
#include "document_meta_store_read_guards.h"
#include "document_subdb_collection_explorer.h"
#include "documentdbconfigscout.h"
#include "feedhandler.h"
#include "i_shared_threading_service.h"
#include "idocumentdbowner.h"
#include "idocumentsubdb.h"
#include "maintenance_jobs_injector.h"
#include "reconfig_params.h"
#include "replay_limiter.h"
#include "replay_throttling_policy.h"
#include "vespa/config-proton.h"

#include <vespa/check_require.h>
#include <vespa/document/repo/documenttyperepo.h>
#include <vespa/metrics/updatehook.h>
#include <vespa/searchcommon/attribute/attribute_initialization_status.h>
#include <vespa/searchcore/proton/attribute/attribute_initialization_status_collector.h>
#include <vespa/searchcore/proton/attribute/attribute_writer.h>
#include <vespa/searchcore/proton/attribute/i_attribute_usage_and_load_info_listener.h>
#include <vespa/searchcore/proton/attribute/imported_attributes_repo.h>
#include <vespa/searchcore/proton/bucketdb/bucket_db_owner.h>
#include <vespa/searchcore/proton/common/statusreport.h>
#include <vespa/searchcore/proton/docsummary/isummarymanager.h>
#include <vespa/searchcore/proton/feedoperation/noopoperation.h>
#include <vespa/searchcore/proton/index/index_writer.h>
#include <vespa/searchcore/proton/initializer/task_runner.h>
#include <vespa/searchcore/proton/metrics/executor_threading_service_stats.h>
#include <vespa/searchcore/proton/metrics/metricswireservice.h>
#include <vespa/searchcore/proton/persistenceengine/commit_and_wait_document_retriever.h>
#include <vespa/searchcore/proton/reference/document_db_reference_resolver.h>
#include <vespa/searchcore/proton/reference/i_document_db_reference_registry.h>
#include <vespa/searchcore/proton/summaryengine/isearchhandler.h>
#include <vespa/searchcorespi/common/i_resource_usage_provider.h>
#include <vespa/searchcorespi/common/resource_usage.h>
#include <vespa/searchcorespi/common/tracing.h>
#include <vespa/searchcorespi/index/warmupconfig.h>
#include <vespa/searchlib/attribute/configconverter.h>
#include <vespa/searchlib/engine/docsumreply.h>
#include <vespa/searchlib/engine/searchreply.h>
#include <vespa/searchlib/util/disk_space_calculator.h>
#include <vespa/vespalib/util/destructor_callbacks.h>
#include <vespa/vespalib/util/exceptions.h>

#include <format>

#include <vespa/log/logf.h>

LOG_SETUP(".proton.server.documentdb");

using vespa::config::search::AttributesConfig;
using vespa::config::search::core::ProtonConfig;
using vespalib::Executor;
using vespalib::IllegalStateException;
using vespalib::JSONStringer;
using vespalib::StateExplorer;
using namespace proton::matching;
using namespace search;
using namespace search::engine;
using namespace search::fef;
using namespace search::index;
using namespace search::transactionlog;
using proton::initializer::InitializerTask;
using proton::initializer::TaskRunner;
using search::TuneFileDocumentDB;
using search::common::FileHeaderContext;
using searchcorespi::IFlushTarget;
using searchcorespi::common::get_tracer;
using searchcorespi::common::IResourceUsageProvider;
using searchcorespi::common::ResourceUsage;
using searchcorespi::common::TransientResourceUsage;
using searchcorespi::index::IThreadService;
using searchcorespi::index::WarmupConfig;
using storage::spi::Timestamp;
using vespalib::GateCallback;
using vespalib::IDestructorCallback;
using vespalib::makeLambdaTask;

namespace proton {

namespace {

index::IndexConfig makeIndexConfig(const ProtonConfig::Index& cfg) {
    return {WarmupConfig(vespalib::from_s(cfg.warmup.time), cfg.warmup.unpack), size_t(cfg.maxflushed)};
}

class MetricsUpdateHook : public metrics::UpdateHook {
    DocumentDB& _db;

public:
    explicit MetricsUpdateHook(DocumentDB& s) : metrics::UpdateHook("documentdb-hook", 5s), _db(s) {}
    void updateMetrics(const MetricLockGuard& guard) override { _db.updateMetrics(guard); }
};

class DocumentDBResourceUsageProvider : public IResourceUsageProvider {
private:
    std::shared_ptr<const DocumentDB> _doc_db;
    vespalib::RetainGuard             _retain_guard;

public:
    explicit DocumentDBResourceUsageProvider(DocumentDB& doc_db) noexcept
        : _doc_db(doc_db.shared_from_this()), _retain_guard(doc_db.retain()) {}

    ResourceUsage get_resource_usage() const override { return _doc_db->get_resource_usage(); }
};

template <typename T> void forceCommitAndWait(IFeedView& feedView, SerialNum serialNum, T keepAlive) {
    vespalib::Gate gate;
    using Keep = vespalib::KeepAlive<std::pair<T, std::shared_ptr<IDestructorCallback>>>;
    feedView.forceCommit(
        CommitParam(serialNum, CommitParam::UpdateStats::SKIP),
        std::make_shared<Keep>(std::make_pair(std::move(keepAlive), std::make_shared<GateCallback>(gate))));
    gate.await();
}

} // namespace

template <typename FunctionType> void DocumentDB::run_in_main_service_thread(FunctionType&& function) {
    _writeService.main().execute(makeLambdaTask(std::forward<FunctionType>(function)));
}

DocumentDB::SP
DocumentDB::create(const std::string& baseDir, DocumentDBConfig::SP currentSnapshot, const std::string& tlsSpec,
                   matching::QueryLimiter&                      queryLimiter,
                   const matching::PostingListPrefetchSettings& prefetch_settings, const DocTypeName& docTypeName,
                   document::BucketSpace bucketSpace, const ProtonConfig& protonCfg, IDocumentDBOwner& owner,
                   ISharedThreadingService&                     shared_service,
                   const search::transactionlog::WriterFactory& tlsWriterFactory,
                   MetricsWireService& metricsWireService, const search::common::FileHeaderContext& fileHeaderContext,
                   std::shared_ptr<search::attribute::Interlock> attribute_interlock, ConfigStore::UP config_store,
                   InitializeThreads initializeThreads, const vespalib::HwInfo& hwInfo,
                   std::shared_ptr<search::diskindex::IPostingListCache> posting_list_cache) {
    return DocumentDB::SP(new DocumentDB(baseDir, std::move(currentSnapshot), tlsSpec, queryLimiter,
                                         prefetch_settings, docTypeName, bucketSpace, protonCfg, owner,
                                         shared_service, tlsWriterFactory, metricsWireService, fileHeaderContext,
                                         std::move(attribute_interlock), std::move(config_store),
                                         std::move(initializeThreads), hwInfo, std::move(posting_list_cache)));
}

DocumentDB::DocumentDB(const std::string& baseDir, DocumentDBConfig::SP configSnapshot, const std::string& tlsSpec,
                       matching::QueryLimiter&                      queryLimiter,
                       const matching::PostingListPrefetchSettings& prefetch_settings, const DocTypeName& docTypeName,
                       document::BucketSpace bucketSpace, const ProtonConfig& protonCfg, IDocumentDBOwner& owner,
                       ISharedThreadingService&                     shared_service,
                       const search::transactionlog::WriterFactory& tlsWriterFactory,
                       MetricsWireService& metricsWireService, const FileHeaderContext& fileHeaderContext,
                       std::shared_ptr<search::attribute::Interlock> attribute_interlock,
                       ConfigStore::UP config_store, InitializeThreads initializeThreads,
                       const vespalib::HwInfo&                               hwInfo,
                       std::shared_ptr<search::diskindex::IPostingListCache> posting_list_cache)
    : DocumentDBConfigOwner(),
      IReplayConfig(),
      IFeedHandlerOwner(),
      IDocumentSubDBOwner(),
      IClusterStateChangedHandler(),
      search::transactionlog::SyncProxy(),
      std::enable_shared_from_this<DocumentDB>(),
      _docTypeName(docTypeName),
      _bucketSpace(bucketSpace),
      _baseDir(baseDir + "/" + _docTypeName.toString()),
      // Only one thread per executor, or performDropFeedView() will fail.
      _writeServiceConfig(configSnapshot->get_threading_service_config()),
      _writeService(shared_service.shared(), shared_service.transport(), shared_service.field_writer(),
                    &shared_service.invokeService(), _writeServiceConfig),
      _initializeThreads(std::move(initializeThreads)),
      _initConfigSnapshot(),
      _initConfigSerialNum(0u),
      _pendingConfigSnapshot(configSnapshot),
      _configMutex(),
      _configCV(),
      _activeConfigSnapshot(),
      _validateAndSanitizeDocStore(protonCfg.validateAndSanitizeDocstore ==
                                   vespa::config::search::core::ProtonConfig::ValidateAndSanitizeDocstore::YES),
      _initGate(),
      _clusterStateHandler(_writeService.main()),
      _bucketHandler(_writeService.main()),
      _indexCfg(makeIndexConfig(protonCfg.index)),
      _config_store(std::move(config_store)),
      _metricsWireService(metricsWireService),
      _metrics(_docTypeName.getName(), owner.getNumThreadsPerSearch()),
      _metricsHook(std::make_unique<MetricsUpdateHook>(*this)),
      _feedView(),
      _refCount(),
      _owner(owner),
      _bucketExecutor(shared_service.bucket_executor()),
      _state(std::make_shared<DDBState>(docTypeName)),
      _resource_usage_forwarder(_writeService.main()),
      _writeFilter(),
      _current_resource_usage_provider(),
      _feedHandler(
          std::make_unique<FeedHandler>(_writeService, tlsSpec, docTypeName, *this, *this, tlsWriterFactory)),
      _subDBs(*this, *this, *_feedHandler, _docTypeName, _writeService, shared_service.shared(), fileHeaderContext,
              std::move(attribute_interlock), metricsWireService, getMetrics(), queryLimiter, prefetch_settings,
              shared_service.nowRef(), _configMutex, _baseDir, hwInfo, posting_list_cache),
      _maintenanceController(shared_service.transport(), _writeService.main(), _refCount, _docTypeName),
      _jobTrackers(),
      _calc(),
      _metricsUpdater(_subDBs, _writeService, _jobTrackers, _writeFilter, *_feedHandler),
      _initializationStatus(std::make_shared<DocumentDBInitializationStatus>(_docTypeName.getName(), _state)),
      _replay_limiter_token() {
    CHECK(configSnapshot);

    LOGF(debug, "DocumentDB({}): Creating database in directory '{}'", _docTypeName.toString(), _baseDir);

    _feedHandler->init(_config_store->getOldestSerialNum());
    _feedHandler->setBucketDBHandler(&_subDBs.getBucketDBHandler());
    saveInitialConfig(configSnapshot);
    resumeSaveConfig();
    SerialNum configSerial = _config_store->getPrevValidSerial(_feedHandler->getPrunedSerialNum() + 1);
    CHECK(configSerial > 0);
    DocumentDBConfig::SP loaded_config;
    _config_store->loadConfig(*configSnapshot, configSerial, loaded_config);
    // Grab relevant parts from pending config
    loaded_config = DocumentDBConfigScout::scout(loaded_config, *_pendingConfigSnapshot.get());
    // Ignore configs that are not relevant during replay of transaction log
    loaded_config = DocumentDBConfig::makeReplayConfig(loaded_config);

    _initConfigSnapshot = loaded_config;
    _initConfigSerialNum = configSerial;
    // Forward changes of cluster state to feed view via us
    _clusterStateHandler.addClusterStateChangedHandler(this);
    // Forward changes of cluster state to bucket handler
    _clusterStateHandler.addClusterStateChangedHandler(&_bucketHandler);

    _writeFilter.setConfig(loaded_config->getMaintenanceConfigSP()->getAttributeUsageFilterConfig());
}

void DocumentDB::registerReference() {
    if (_state->getAllowReconfig()) {
        auto registry = _owner.getDocumentDBReferenceRegistry();
        if (registry) {
            auto reference = _subDBs.getReadySubDB()->getDocumentDBReference();
            if (reference) {
                registry->add(_docTypeName.getName(), reference);
            }
        }
    }
}

void DocumentDB::setActiveConfig(DocumentDBConfig::SP config) {
    lock_guard guard(_configMutex);
    registerReference();
    _activeConfigSnapshot = std::move(config);
    _configCV.notify_all();
}

DocumentDBConfig::SP DocumentDB::getActiveConfig() const {
    lock_guard guard(_configMutex);
    return _activeConfigSnapshot;
}

void DocumentDB::internalInit() {
    (void)_state->enterLoadState();
    run_in_main_service_thread([this]() { initManagers(); });
}

class InitDoneTask : public vespalib::Executor::Task {
    DocumentDB::InitializeThreads _initializeThreads;
    std::shared_ptr<TaskRunner>   _taskRunner;
    DocumentDBConfig::SP          _configSnapshot;
    DocumentDB&                   _self;

public:
    InitDoneTask(DocumentDB::InitializeThreads initializeThreads, std::shared_ptr<TaskRunner> taskRunner,
                 DocumentDBConfig::SP configSnapshot, DocumentDB& self)
        : _initializeThreads(std::move(initializeThreads)),
          _taskRunner(std::move(taskRunner)),
          _configSnapshot(std::move(configSnapshot)),
          _self(self) {}

    ~InitDoneTask() override;

    void run() override { _self.initFinish(std::move(_configSnapshot)); }
};

InitDoneTask::~InitDoneTask() = default;

void DocumentDB::initManagers() {
    // Called by document db main executor thread
    DocumentDBConfig::SP configSnapshot(_initConfigSnapshot);
    _initConfigSnapshot.reset();
    InitializerTask::SP rootTask = _subDBs.createInitializer(*configSnapshot, _initConfigSerialNum, _indexCfg);
    {
        std::vector<std::shared_ptr<AttributeInitializationStatus>> attribute_initialization_statuses;
        AttributeInitializationStatusCollector                      visitor(attribute_initialization_statuses);
        rootTask->accept_visitor(visitor);
        _initializationStatus->set_attribute_initialization_statuses(std::move(attribute_initialization_statuses));
    }
    InitializeThreads initializeThreads = _initializeThreads;
    _initializeThreads.reset();
    std::shared_ptr<TaskRunner> taskRunner(std::make_shared<TaskRunner>(*initializeThreads));
    auto                        doneTask =
        std::make_unique<InitDoneTask>(std::move(initializeThreads), taskRunner, std::move(configSnapshot), *this);
    auto tracer = get_tracer();
    auto parent_span = _state->state_span();
    auto scope = tracer->WithActiveSpan(parent_span);
    taskRunner->runTask(rootTask, _writeService.main(), std::move(doneTask));
}

void DocumentDB::initFinish(DocumentDBConfig::SP configSnapshot) {
    // Called by document db main executor thread
    CHECK(_writeService.main().isCurrentThread());
    _bucketHandler.setReadyBucketHandler(_subDBs.getReadySubDB()->getDocumentMetaStoreContext().get());
    _subDBs.initViews(*configSnapshot);
    syncFeedView();
    // Check that feed view has been activated.
    CHECK(_feedView.get());
    setActiveConfig(std::move(configSnapshot));
    wait_for_replay_limiter_token();
}

std::unique_ptr<DocumentDBReconfig> DocumentDB::prepare_reconfig(const DocumentDBConfig&  new_config_snapshot,
                                                                 std::optional<SerialNum> serial_num) {
    auto active_config_snapshot = getActiveConfig();
    auto cmpres = active_config_snapshot->compare(new_config_snapshot);
    if (_state->getState() == DDBState::State::APPLY_LIVE_CONFIG) {
        cmpres.importedFieldsChanged = true;
    }
    const ReconfigParams reconfig_params(cmpres);
    return _subDBs.prepare_reconfig(new_config_snapshot, reconfig_params, serial_num);
}

void DocumentDB::enterReprocessState() {
    // Called by document db main executor thread
    CHECK(_writeService.main().isCurrentThread());
    if (!_state->enterReprocessState()) {
        return;
    }
    ReprocessingRunner& runner = _subDBs.getReprocessingRunner();
    if (!runner.empty()) {
        runner.run();
        NoopOperation op;
        (void)_feedHandler->storeOperationSync(op);
        sync(op.getSerialNum());
        _subDBs.pruneRemovedFields(op.getSerialNum());
    }
    _subDBs.onReprocessDone(_feedHandler->getSerialNum());
    enterOnlineState();
}

void DocumentDB::enterOnlineState() {
    // Called by document db main executor thread
    CHECK(_writeService.main().isCurrentThread());
    // Ensure that all replayed operations are committed to memory structures
    _feedView.get()->forceCommitAndWait(CommitParam(_feedHandler->getSerialNum(), CommitParam::UpdateStats::SKIP));

    (void)_state->enterOnlineState();
    // Consider delayed pruning of transaction log and config history
    _feedHandler->considerDelayedPrune();
    performStartMaintenance();
}

void DocumentDB::performReconfig(DocumentDBConfig::SP                configSnapshot,
                                 std::unique_ptr<DocumentDBReconfig> prepared_reconfig) {
    // Called by document db main executor thread
    applyConfig(std::move(configSnapshot), getCurrentSerialNumber(), std::move(prepared_reconfig));
    if (_state->getState() == DDBState::State::APPLY_LIVE_CONFIG) {
        enterReprocessState();
    }
}

void DocumentDB::applySubDBConfig(const DocumentDBConfig& newConfigSnapshot, SerialNum serialNum,
                                  const ReconfigParams& params, const DocumentDBReconfig& prepared_reconfig) {
    auto registry = _owner.getDocumentDBReferenceRegistry();
    auto oldRepo = _activeConfigSnapshot->getDocumentTypeRepoSP();
    auto oldDocType = oldRepo->getDocumentType(_docTypeName.getName());
    CHECK(oldDocType != nullptr);
    const auto& newRepo = newConfigSnapshot.getDocumentTypeRepoSP();
    auto        newDocType = newRepo->getDocumentType(_docTypeName.getName());
    CHECK(newDocType != nullptr);
    DocumentDBReferenceResolver resolver(*registry, *newDocType, newConfigSnapshot.getImportedFieldsConfig(),
                                         *oldDocType, _refCount, _writeService.field_writer(),
                                         _state->getAllowReconfig());
    _subDBs.applyConfig(newConfigSnapshot, *_activeConfigSnapshot, serialNum, params, resolver, prepared_reconfig);
}

void DocumentDB::applyConfig(DocumentDBConfig::SP configSnapshot, SerialNum serialNum,
                             std::unique_ptr<DocumentDBReconfig> prepared_reconfig) {
    // Always called by document db main executor thread:
    // Called by performReconfig() by document db executor thread during normal
    // feed mode and when switching to normal feed mode after replay.
    // Called by replayConfig() in visitor callback by document db main executor thread
    // when using config from transaction log.
    if (_state->getClosed()) {
        LOGF(error, "Applying config to closed document db");
        return;
    }

    auto                               start_time = vespalib::steady_clock::now();
    DocumentDBConfig::ComparisonResult cmpres;
    {
        lock_guard guard(_configMutex);
        CHECK(_activeConfigSnapshot.get());
        if (configSnapshot->getDelayedAttributeAspects()) {
            _state->setConfigState(DDBState::ConfigState::NEED_RESTART);
            LOGF(info, "DocumentDB({}): Delaying attribute aspect changes: need restart", _docTypeName.toString());
        }
        cmpres = _activeConfigSnapshot->compare(*configSnapshot);
    }
    if (_state->getState() == DDBState::State::APPLY_LIVE_CONFIG) {
        cmpres.importedFieldsChanged = true;
    }
    const ReconfigParams params(cmpres);

    // Save config via config manager if replay is done.
    auto replay_config = DocumentDBConfig::makeReplayConfig(configSnapshot);
    bool equalReplayConfig = (*replay_config == *DocumentDBConfig::makeReplayConfig(_activeConfigSnapshot));
    bool tlsReplayDone = _feedHandler->getTransactionLogReplayDone();
    bool save_config = !equalReplayConfig && tlsReplayDone;
    FeedHandler::CommitResult commit_result;
    if (save_config) {
        sync(_feedHandler->getSerialNum());
        serialNum = _feedHandler->inc_serial_num();
        _config_store->saveConfig(*replay_config, serialNum);
        replay_config.reset();
        // save entry in transaction log
        NewConfigOperation op(serialNum, *_config_store);
        commit_result = _feedHandler->storeOperationSync(op);
        sync(op.getSerialNum());
    }
    {
        bool elidedConfigSave = equalReplayConfig && tlsReplayDone;
        forceCommitAndWait(*_feedView.get(), elidedConfigSave ? serialNum : serialNum - 1, std::move(commit_result));
    }
    _subDBs.complete_prepare_reconfig(*prepared_reconfig, serialNum);
    if (params.shouldMaintenanceControllerChange()) {
        _maintenanceController.killJobs();
    }

    if (_state->getState() >= DDBState::State::APPLY_LIVE_CONFIG) {
        _writeServiceConfig.update(configSnapshot->get_threading_service_config());
    }
    _writeService.set_task_limits(_writeServiceConfig.main_task_limit(), _writeServiceConfig.defaultTaskLimit(),
                                  _writeServiceConfig.defaultTaskLimit());
    if (params.shouldSubDbsChange()) {
        applySubDBConfig(*configSnapshot, serialNum, params, *prepared_reconfig);
        if (serialNum < _feedHandler->get_replay_end_serial_num()) {
            // Not last entry in tls.  Reprocessing should already be done.
            _subDBs.getReprocessingRunner().reset();
        }
        if (_state->getState() == DDBState::State::ONLINE) {
            // Changes applied while online should not trigger reprocessing
            CHECK(_subDBs.getReprocessingRunner().empty());
        }
        syncFeedView();
    }
    if (params.shouldIndexManagerChange()) {
        setIndexSchema(*configSnapshot, serialNum);
    }
    if (!configSnapshot->getDelayedAttributeAspects()) {
        if (_state->getDelayedConfig()) {
            LOGF(info, "DocumentDB({}): Stopped delaying attribute aspect changes", _docTypeName.toString());
        }
        _state->clearDelayedConfig();
    }
    setActiveConfig(configSnapshot);
    if (params.shouldMaintenanceControllerChange() || _maintenanceController.getPaused()) {
        forwardMaintenanceConfig();
    }
    _writeFilter.setConfig(configSnapshot->getMaintenanceConfigSP()->getAttributeUsageFilterConfig());
    if (_subDBs.getReprocessingRunner().empty()) {
        _subDBs.pruneRemovedFields(serialNum);
    }
    auto prepare_start_time = prepared_reconfig->start_time();
    prepared_reconfig.reset();
    auto        end_time = vespalib::steady_clock::now();
    auto        state_string = DDBState::getStateString(_state->getState());
    auto        config_state_string = DDBState::getConfigStateString(_state->getConfigState());
    std::string saved_string(save_config ? "yes" : "no");
    LOGF(info,
         "DocumentDB({}): Applied config, state={}, config_state={}, saved={}, serialNum={}, {:.3f}s of {:.3f}s in "
         "write thread",
         _docTypeName.toString(), state_string, config_state_string, saved_string, serialNum,
         vespalib::to_s(end_time - start_time), vespalib::to_s(end_time - prepare_start_time));
}

void DocumentDB::tearDownReferences() {
    // Called by document db main executor thread
    auto registry = _owner.getDocumentDBReferenceRegistry();
    auto activeConfig = getActiveConfig();
    auto repo = activeConfig->getDocumentTypeRepoSP();
    auto docType = repo->getDocumentType(_docTypeName.getName());
    CHECK(docType != nullptr);
    DocumentDBReferenceResolver resolver(*registry, *docType, activeConfig->getImportedFieldsConfig(), *docType,
                                         _refCount, _writeService.field_writer(), false);
    _subDBs.tearDownReferences(resolver);
    registry->remove(_docTypeName.getName());
}

void DocumentDB::close() {
    waitForOnlineState();
    {
        lock_guard guard(_configMutex);
        _state->enterShutdownState();
        _configCV.notify_all();
    }
    // Abort any ongoing maintenance
    stopMaintenance();
    run_in_main_service_thread([this]() {
        _feedView.get()->forceCommitAndWait(
            search::CommitParam(getCurrentSerialNumber(), search::CommitParam::UpdateStats::SKIP));
        tearDownReferences();
    });
    _writeService.main().sync();
    // Wait until inflight feed operations to this document db has left.
    // Caller should have removed document DB from feed router.
    _refCount.waitForZeroRefCount();

    run_in_main_service_thread([this]() {
        _feedView.get()->forceCommitAndWait(
            search::CommitParam(getCurrentSerialNumber(), search::CommitParam::UpdateStats::SKIP));
    });
    _writeService.main().sync();

    // The attributes in the ready sub db is also the total set of attributes.
    DocumentDBTaggedMetrics& metrics = getMetrics();
    _metricsWireService.set_attributes(metrics.ready.attributes, {});
    _metricsWireService.set_attributes(metrics.notReady.attributes, {});

    // Tear down index metrics
    _metricsWireService.set_index_fields(metrics.ready.index, {});

    run_in_main_service_thread([this]() { closeSubDBs(); });
    // What about queued tasks ?
    _writeService.shutdown();
    _maintenanceController.kill();
    _feedHandler->close();
    // Assumes that feed engine has been closed.  If only this document DB
    // is going away while system is still up and running then caller must
    // ensure that routing has been torn down and pending messages have been
    // drained.  This goes for all facets: feeding, tls replay,
    // matching, summary fetch, flushing, resource usage sampling and reconfig.
    _feedView.clear();
    _subDBs.clearViews();
    _state->enterDeadState();
}

DocumentDB::~DocumentDB() {
    close();
    // Remove forwarding of cluster state change
    _clusterStateHandler.removeClusterStateChangedHandler(&_bucketHandler);
    _clusterStateHandler.removeClusterStateChangedHandler(this);
}

void DocumentDB::closeSubDBs() {
    _subDBs.close();
}

size_t DocumentDB::getNumDocs() const {
    if (_state->get_load_done()) {
        return _subDBs.getReadySubDB()->getNumDocs();
    } else {
        return 0u;
    }
}

ActiveDocs DocumentDB::getNumActiveDocs() const {
    if (_state->get_load_done()) {
        return {_subDBs.getReadySubDB()->getNumActiveDocs(), _subDBs.getBucketDB().getNumActiveDocs()};
    } else {
        return {0u, 0u};
    }
}

void DocumentDB::saveInitialConfig(std::shared_ptr<DocumentDBConfig> configSnapshot) {
    // Only called from ctor

    lock_guard guard(_configMutex);
    if (_config_store->getBestSerialNum() != 0) {
        return; // Initial config already present
    }

    SerialNum confSerial = _feedHandler->inc_replay_end_serial_num();
    _feedHandler->setSerialNum(confSerial);
    // Elide save of new config entry in transaction log, it would be
    // pruned at once anyway.
    // save noop entry in transaction log
    NoopOperation op;
    op.setSerialNum(_feedHandler->inc_replay_end_serial_num());
    (void)_feedHandler->storeOperationSync(op);
    sync(op.getSerialNum());
    // Wipe everything in transaction log before initial config.
    try {
        _feedHandler->tlsPrune(confSerial); // throws on error
    } catch (const vespalib::IllegalStateException& e) {
        LOGF(warning, "DocumentDB({}): saveInitialConfig() failed pruning due to '{}'", _docTypeName.toString(),
             e.what());
    }
    auto replay_config = DocumentDBConfig::makeReplayConfig(configSnapshot);
    _config_store->saveConfig(*replay_config, confSerial);
}

void DocumentDB::resumeSaveConfig() {
    SerialNum bestSerial = _config_store->getBestSerialNum();
    CHECK(bestSerial != 0);
    if (bestSerial != _feedHandler->get_replay_end_serial_num() + 1) {
        return;
    }
    LOGF(warning, "DocumentDB({}): resumeSaveConfig() resuming save config for serial {}", _docTypeName.toString(),
         bestSerial);
    // proton was interrupted when saving later config.
    SerialNum confSerial = _feedHandler->inc_replay_end_serial_num();
    CHECK(confSerial == bestSerial);
    // resume operation, i.e. save config entry in transaction log
    NewConfigOperation op(confSerial, *_config_store);
    (void)_feedHandler->storeOperationSync(op);
    sync(op.getSerialNum());
}

void DocumentDB::onTransactionLogReplayDone() {
    // Called by document db main executor thread
    _subDBs.onReplayDone();
    if (!_owner.isInitializing()) {
        // This document db is added when system is up,
        // must signal that all existing buckets must be checked.
        notifyAllBucketsChanged();
    }
}

void DocumentDB::onPerformPrune(SerialNum flushedSerial) {
    if (!getAllowPrune()) {
        CHECK(_state->getClosed());
        return;
    }
    _config_store->prune(flushedSerial);
}

bool DocumentDB::getAllowPrune() const {
    return _state->getAllowPrune();
}

void DocumentDB::start() {
    LOGF(debug, "DocumentDB({}): Database starting.", _docTypeName.toString());

    internalInit();
}

void DocumentDB::waitForInitDone() {
    _initGate.await();
}

void DocumentDB::wait_for_replay_limiter_token() {
    // Called by document db main executor thread
    CHECK(_writeService.main().isCurrentThread());
    (void)_state->enter_wait_for_replay_limiter_token_state();
    _owner.replay_limiter()->async_acquire_token(shared_from_this());
    _initGate.countDown();
}

void DocumentDB::startTransactionLogReplay() {
    // Called by document db main executor thread
    CHECK(_writeService.main().isCurrentThread());
    // This configSnapshot is only used to reuse DocumentTypeRepo
    // and TuneFile when loading configs during replay.
    DocumentDBConfig::SP configSnapshot = getActiveConfig();
    IDocumentSubDB*      readySubDB = _subDBs.getReadySubDB();
    SerialNum            oldestFlushedSerial = getOldestFlushedSerial();
    SerialNum            newestFlushedSerial = getNewestFlushedSerial();
    (void)_state->enterReplayTransactionLogState();
    _feedHandler->replayTransactionLog(readySubDB->getIndexManager()->getFlushedSerialNum(),
                                       readySubDB->getSummaryManager()->getBackingStore().lastSyncToken(),
                                       oldestFlushedSerial, newestFlushedSerial, *_config_store,
                                       _owner.shared_replay_throttler());
    _initializationStatus->set_replay_progress_producer(_feedHandler->get_tls_replay_progress());

    LOGF(debug, "DocumentDB({}): Database started.", _docTypeName.toString());
}

std::shared_ptr<std::vector<IDocumentRetriever::SP>>
DocumentDB::getDocumentRetrievers(IDocumentRetriever::ReadConsistency consistency) {
    return _subDBs.getRetrievers(consistency);
}

SerialNum DocumentDB::getOldestFlushedSerial() {
    return _subDBs.getOldestFlushedSerial();
}

SerialNum DocumentDB::getNewestFlushedSerial() {
    return _subDBs.getNewestFlushedSerial();
}

std::unique_ptr<SearchReply> DocumentDB::match(const SearchRequest& req, vespalib::ThreadBundle& threadBundle) const {
    ISearchHandler::SP view(_subDBs.getReadySubDB()->getSearchView());
    return view->match(req, threadBundle);
}

std::unique_ptr<DocsumReply> DocumentDB::getDocsums(const DocsumRequest& request) {
    ISearchHandler::SP view(_subDBs.getReadySubDB()->getSearchView());
    return view->getDocsums(request);
}

IFlushTarget::List DocumentDB::getFlushTargets() {
    if (!_state->get_load_done()) {
        return {};
    }
    IFlushTarget::List flushTargets = _subDBs.getFlushTargets();
    return _jobTrackers.trackFlushTargets(flushTargets);
}

void DocumentDB::flushDone(SerialNum flushedSerial) {
    _feedHandler->flushDone(flushedSerial);
}

void DocumentDB::setIndexSchema(const DocumentDBConfig& configSnapshot, SerialNum serialNum) {
    // Called by document db main executor thread
    _subDBs.getReadySubDB()->setIndexSchema(configSnapshot.getSchemaSP(), serialNum);

    // TODO: Adjust tune.
}

void DocumentDB::reconfigure(DocumentDBConfig::SP snapshot) {
    // Called by proton executor thread (c.f. ProtonConfigurer::configureDocumentDB)
    _pendingConfigSnapshot.set(snapshot);
    auto active_snapshot = getActiveConfig();
    CHECK(active_snapshot);
    CHECK(_state->getAllowReconfig());
    snapshot = DocumentDBConfig::makeDelayedAttributeAspectConfig(snapshot, *active_snapshot);
    auto prepared_reconfig = prepare_reconfig(*snapshot, std::nullopt);
    run_in_main_service_thread([this, snapshot, prepared_reconfig = std::move(prepared_reconfig)]() mutable {
        performReconfig(snapshot, std::move(prepared_reconfig));
    });
    // Wait for config to be applied, or for document db close
    std::unique_lock<std::mutex> guard(_configMutex);
    while ((_activeConfigSnapshot->getGeneration() < snapshot->getGeneration()) && !_state->getClosed()) {
        _configCV.wait(guard);
    }
}

void DocumentDB::enterRedoReprocessState() {
    CHECK(_writeService.main().isCurrentThread());
    _replay_limiter_token.reset();
    ReprocessingRunner& runner = _subDBs.getReprocessingRunner();
    if (!runner.empty()) {
        if (!_state->enterRedoReprocessState()) {
            return;
        }
        runner.run();
        _subDBs.onReprocessDone(_feedHandler->getSerialNum());
        NoopOperation op;
        (void)_feedHandler->storeOperationSync(op);
        sync(op.getSerialNum());
        _subDBs.pruneRemovedFields(op.getSerialNum());
    }
    enter_doc_store_validation_state();
}

void DocumentDB::enter_doc_store_validation_state() {
    CHECK(_writeService.main().isCurrentThread());
    if (!_state->enter_doc_store_validation_state()) {
        return;
    }
    if (_validateAndSanitizeDocStore || _subDBs.requires_doc_store_validation()) {
        LOGF(info, "Validating documentdb {}", getName());
        SerialNum serialNum = _feedHandler->getSerialNum();
        sync(serialNum);
        _subDBs.validateDocStore(*_feedHandler, serialNum);
    }
    enterApplyLiveConfigState();
}

void DocumentDB::enterApplyLiveConfigState() {
    CHECK(_writeService.main().isCurrentThread());
    // Enable reconfig and queue currently pending config as executor task.
    {
        lock_guard guard(_configMutex);
        (void)_state->enterApplyLiveConfigState();
    }
    auto new_config_snapshot = _pendingConfigSnapshot.get();
    auto prepared_reconfig = prepare_reconfig(*new_config_snapshot, std::nullopt);
    run_in_main_service_thread(
        [this, new_config_snapshot, prepared_reconfig = std::move(prepared_reconfig)]() mutable {
            performReconfig(std::move(new_config_snapshot), std::move(prepared_reconfig));
        });
}

StatusReport::UP DocumentDB::reportStatus() const {
    StatusReport::Params  params("documentdb:" + _docTypeName.toString());
    const DDBState::State rawState = _state->getState();
    {
        const std::string state(DDBState::getStateString(rawState));
        const std::string configState(DDBState::getConfigStateString(_state->getConfigState()));
        params.internalState(state).internalConfigState(configState);
    }

    if (_initGate.getCount() != 0) {
        return StatusReport::create(
            params.state(StatusReport::PARTIAL).message("DocumentDB initializing components"));
    } else if (rawState == DDBState::State::WAIT_FOR_REPLAY_LIMITER_TOKEN) {
        return StatusReport::create(
            params.state(StatusReport::PARTIAL).message("DocumentDB waiting for replay limiter token"));
    } else if (_feedHandler->isDoingReplay()) {
        float progress = _feedHandler->getReplayProgress() * 100.0f;
        auto  msg =
            std::format("DocumentDB replay transaction log on startup ({}% done)", static_cast<uint32_t>(progress));
        return StatusReport::create(params.state(StatusReport::PARTIAL).progress(progress).message(msg));
    } else if (rawState == DDBState::State::DOC_STORE_VALIDATION) {
        return StatusReport::create(
            params.state(StatusReport::PARTIAL).message("DocumentDB validate document store"));
    } else if (rawState == DDBState::State::APPLY_LIVE_CONFIG) {
        return StatusReport::create(
            params.state(StatusReport::PARTIAL).message("DocumentDB apply live config on startup"));
    } else if (rawState == DDBState::State::REPROCESS || rawState == DDBState::State::REDO_REPROCESS) {
        float progress = _subDBs.getReprocessingProgress() * 100.0f;
        auto  msg = std::format("DocumentDB reprocess on startup ({}% done)", static_cast<uint32_t>(progress));
        return StatusReport::create(params.state(StatusReport::PARTIAL).progress(progress).message(msg));
    } else if (_state->getDelayedConfig()) {
        return StatusReport::create(
            params.state(StatusReport::PARTIAL).message("DocumentDB delaying attribute aspects changes in config"));
    } else {
        return StatusReport::create(params.state(StatusReport::UPOK));
    }
}

void DocumentDB::replayConfig(search::SerialNum serialNum) {
    // Called by document db main executor thread during transaction log replay.
    DocumentDBConfig::SP configSnapshot = getActiveConfig();
    if (!configSnapshot) {
        LOGF(warning, "DocumentDB({}): Missing old config when replaying config, serialNum={}",
             _docTypeName.toString(), serialNum);
        return;
    }
    // Load config to replay
    _config_store->loadConfig(*configSnapshot, serialNum, configSnapshot);
    // Grab relevant parts from pending config
    configSnapshot = DocumentDBConfigScout::scout(configSnapshot, *_pendingConfigSnapshot.get());
    // Ignore configs that are not relevant during replay of transaction log
    configSnapshot = DocumentDBConfig::makeReplayConfig(configSnapshot);
    auto prepared_reconfig = prepare_reconfig(*configSnapshot, serialNum);
    applyConfig(configSnapshot, serialNum, std::move(prepared_reconfig));
    LOGF(info, "DocumentDB({}): Replayed config with serialNum={}", _docTypeName.toString(), serialNum);
}

int64_t DocumentDB::getActiveGeneration() const {
    lock_guard guard(_configMutex);
    return _activeConfigSnapshot ? _activeConfigSnapshot->getGeneration() : 0;
}

void DocumentDB::syncFeedView() {
    CHECK(_writeService.main().isCurrentThread());
    IFeedView::SP newFeedView(_subDBs.getFeedView());

    _maintenanceController.killJobs();

    _feedView.set(newFeedView);
    _feedHandler->setActiveFeedView(newFeedView.get());
    _subDBs.createRetrievers();
    _subDBs.maintenanceSync(_maintenanceController);
}

bool DocumentDB::hasDocument(const document::DocumentId& id) {
    return _subDBs.getReadySubDB()->hasDocument(id);
}

void DocumentDB::injectMaintenanceJobs(const DocumentDBMaintenanceConfig& config) {
    // Called by document db main executor thread
    _maintenanceController.killJobs();
    MaintenanceJobsInjector::injectJobs(
        _maintenanceController, config, _bucketExecutor,
        *_feedHandler, // IHeartBeatHandler
        *_feedHandler, // IOperationStorer
        _subDBs.getBucketCreateNotifier(), _bucketSpace,
        *_feedHandler,        // IPruneRemovedDocumentsHandler
        *_feedHandler,        // IDocumentMoveHandler
        _clusterStateHandler, // IBucketModifiedHandler
        _clusterStateHandler, // IClusterStateChangedNotifier
        _bucketHandler,       // IBucketStateChangedNotifier
        _calc,                // IBucketStateCalculator::SP
        _resource_usage_forwarder, _jobTrackers, _subDBs.getReadySubDB()->getAttributeManager(),
        _subDBs.getNotReadySubDB()->getAttributeManager(), _writeFilter,
        _owner.get_lid_space_compaction_job_token_source(), _subDBs.getReadySubDB()->getIndexManager());
}

void DocumentDB::performStartMaintenance() {
    // Called by document db main executor thread
    // Only start once, after replay done

    std::shared_ptr<DocumentDBConfig> activeConfig;
    {
        lock_guard guard(_configMutex);
        if (_state->getClosed()) {
            return;
        }
        activeConfig = _activeConfigSnapshot;
    }
    CHECK(activeConfig);
    if (_maintenanceController.getStopping()) {
        return;
    }
    auto maintenanceConfig = activeConfig->getMaintenanceConfigSP();
    injectMaintenanceJobs(*maintenanceConfig);
    _maintenanceController.start();
}

void DocumentDB::stopMaintenance() {
    _maintenanceController.stop();
}

void DocumentDB::forwardMaintenanceConfig() {
    // Called by document db main executor thread
    DocumentDBConfig::SP activeConfig = getActiveConfig();
    CHECK(activeConfig);
    auto maintenanceConfig(activeConfig->getMaintenanceConfigSP());
    if (!_state->getClosed()) {
        if (_maintenanceController.getPaused()) {
            injectMaintenanceJobs(*maintenanceConfig);
        }
        _maintenanceController.newConfig();
    }
}

void DocumentDB::notifyClusterStateChanged(const std::shared_ptr<IBucketStateCalculator>& newCalc) {
    // Called by document db main executor thread
    _calc = newCalc; // Save for maintenance job injection
    // Forward changes of cluster state to feed view
    IFeedView::SP feedView(_feedView.get());
    if (feedView) {
        // Try downcast to avoid polluting API
        auto* cfv = dynamic_cast<CombiningFeedView*>(feedView.get());
        if (cfv != nullptr) {
            cfv->setCalculator(newCalc);
        }
    }
    _subDBs.setBucketStateCalculator(newCalc, std::shared_ptr<vespalib::IDestructorCallback>());
}

namespace {

void notifyBucketsChanged(const documentmetastore::IBucketHandler& metaStore, IBucketModifiedHandler& handler,
                          const std::string& name) {
    bucketdb::Guard          guard = metaStore.getBucketDB().takeGuard();
    document::BucketId::List buckets = guard->getBuckets();
    for (document::BucketId bucketId : buckets) {
        handler.notifyBucketModified(bucketId);
    }
    LOGF(debug, "notifyBucketsChanged({}, {})", name, buckets.size());
}

} // namespace

void DocumentDB::notifyAllBucketsChanged() {
    // Called by document db main executor thread
    notifyBucketsChanged(_subDBs.getReadySubDB()->getDocumentMetaStoreContext().get(), _clusterStateHandler, "ready");
    notifyBucketsChanged(_subDBs.getRemSubDB()->getDocumentMetaStoreContext().get(), _clusterStateHandler, "removed");
    notifyBucketsChanged(_subDBs.getNotReadySubDB()->getDocumentMetaStoreContext().get(), _clusterStateHandler,
                         "notready");
}

void DocumentDB::updateMetrics(const metrics::MetricLockGuard& guard) {
    if (_state->getState() < DDBState::State::WAIT_FOR_REPLAY_LIMITER_TOKEN) {
        return;
    }
    _metricsUpdater.updateMetrics(guard, _metrics);
    _maintenanceController.updateMetrics(_metrics);
    auto heart_beat_time = _feedHandler->get_heart_beat_time();
    if (heart_beat_time != vespalib::steady_time()) {
        vespalib::steady_time now = vespalib::steady_clock::now();
        _metrics.heart_beat_age.set(vespalib::to_s(now - heart_beat_time));
    } else {
        _metrics.heart_beat_age.set(0.0);
    }
}

void DocumentDB::sync(SerialNum syncTo) {
    LOGF(spam, "DocumentDB({}): sync(): serialNum={}", _docTypeName.toString(), syncTo);
    _feedHandler->syncTls(syncTo);
}

SerialNum DocumentDB::getCurrentSerialNumber() const {
    // Called by flush scheduler thread, by document db main executor task or
    // visitor callback.
    // XXX: Contains future value during replay.
    return _feedHandler->getSerialNum();
}

void DocumentDB::waitForOnlineState() {
    _state->waitForOnlineState();
}

std::string DocumentDB::getName() const {
    return _docTypeName.getName();
}

document::BucketSpace DocumentDB::getBucketSpace() const {
    return _bucketSpace;
}

uint32_t DocumentDB::getDistributionKey() const {
    return _owner.getDistributionKey();
}

void DocumentDB::receive_replay_limiter_token(std::shared_ptr<ReplayLimiterToken> token) noexcept {
    auto task = makeLambdaTask(
        [this, token(std::move(token))]() mutable { handle_receive_replay_limiter_token(std::move(token)); });
    (void)_writeService.main().execute(std::move(task));
}

void DocumentDB::handle_receive_replay_limiter_token(std::shared_ptr<ReplayLimiterToken> token) noexcept {
    _replay_limiter_token = std::move(token);
    startTransactionLogReplay();
}

std::shared_ptr<const IResourceUsageProvider> DocumentDB::resource_usage_provider() {
    lock_guard guard(_configMutex);
    if (_state->getClosed()) {
        return {}; // Not safe to access anymore
    }
    /*
     * If we have a current provider then return it. This is currently mandated by the identity check in
     * DiskMemUsageSampler::remove_resource_usage_provider().
     */
    auto current_provider = _current_resource_usage_provider.lock();
    if (current_provider) {
        return current_provider;
    }
    auto result = std::make_shared<DocumentDBResourceUsageProvider>(*this);
    _current_resource_usage_provider = result;
    return result;
}

searchcorespi::common::ResourceUsage DocumentDB::get_resource_usage() const {
    if (!_state->get_load_done()) {
        return ResourceUsage{};
    }
    auto resource_usage = _subDBs.get_resource_usage();
    auto config_store_size_on_disk = _config_store->get_size_on_disk();
    //  Account for document db directory.
    auto size_on_disk_overhead = DiskSpaceCalculator::directory_placeholder_size();
    auto extra_size_on_disk = size_on_disk_overhead + config_store_size_on_disk;
    resource_usage.merge(ResourceUsage{TransientResourceUsage{}, extra_size_on_disk});
    return resource_usage;
}

void DocumentDB::set_attribute_usage_listener(std::unique_ptr<IAttributeUsageAndLoadInfoListener> listener) {
    _writeFilter.set_listener(std::move(listener));
}

matching::SessionManager& DocumentDB::session_manager() {
    return _owner.session_manager();
}

std::shared_ptr<DocumentDBInitializationStatus> DocumentDB::get_initialization_status() const {
    return _initializationStatus;
}

} // namespace proton
