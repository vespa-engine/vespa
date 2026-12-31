// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "proton.h"

#include "disk_mem_usage_sampler.h"
#include "document_db_explorer.h"
#include "document_db_initialization_status.h"
#include "documentdbconfig.h"
#include "fileconfigmanager.h"
#include "flushhandlerproxy.h"
#include "hw_info_explorer.h"
#include "initialize_threads_calculator.h"
#include "maintenance_job_token_source.h"
#include "malloc_info_explorer.h"
#include "memoryflush.h"
#include "persistencehandlerproxy.h"
#include "posting_list_prefetch_config.h"
#include "prepare_restart_handler.h"
#include "proton_config_snapshot.h"
#include "proton_disk_layout.h"
#include "proton_thread_pools_explorer.h"
#include "replay_limiter.h"
#include "replay_throttling_policy.h"
#include "resource_usage_explorer.h"
#include "resource_usage_write_filter.h"
#include "searchhandlerproxy.h"
#include "simpleflush.h"

#include <vespa/check_require.h>
#include <vespa/document/base/exceptions.h>
#include <vespa/document/datatype/documenttype.h>
#include <vespa/document/repo/documenttyperepo.h>
#include <vespa/fastos/file_interface.h>
#include <vespa/fnet/transport.h>
#include <vespa/metrics/updatehook.h>
#include <vespa/searchcore/proton/attribute/attribute_usage_notifier.h>
#include <vespa/searchcore/proton/attribute/i_attribute_usage_and_load_info_listener.h>
#include <vespa/searchcore/proton/common/scheduled_forward_executor.h>
#include <vespa/searchcore/proton/flushengine/flush_engine_explorer.h>
#include <vespa/searchcore/proton/flushengine/flushengine.h>
#include <vespa/searchcore/proton/flushengine/tls_stats_factory.h>
#include <vespa/searchcore/proton/matchengine/matchengine.h>
#include <vespa/searchcore/proton/matching/session_manager_explorer.h>
#include <vespa/searchcore/proton/metrics/content_proton_metrics.h>
#include <vespa/searchcore/proton/metrics/metrics_engine.h>
#include <vespa/searchcore/proton/persistenceengine/persistenceengine.h>
#include <vespa/searchcore/proton/reference/document_db_reference_registry.h>
#include <vespa/searchcore/proton/summaryengine/summaryengine.h>
#include <vespa/searchcorespi/common/i_resource_usage_provider.h>
#include <vespa/searchcorespi/common/resource_usage.h>
#include <vespa/searchcorespi/common/tracing.h>
#include <vespa/searchlib/attribute/interlock.h>
#include <vespa/searchlib/common/packets.h>
#include <vespa/searchlib/diskindex/posting_list_cache.h>
#include <vespa/searchlib/transactionlog/trans_log_server_explorer.h>
#include <vespa/searchlib/transactionlog/translogserverapp.h>
#include <vespa/searchlib/util/disk_space_calculator.h>
#include <vespa/searchlib/util/fileheadertk.h>
#include <vespa/vespalib/data/slime/cursor.h>
#include <vespa/vespalib/io/fileutil.h>
#include <vespa/vespalib/net/http/state_server.h>
#include <vespa/vespalib/util/blockingthreadstackexecutor.h>
#include <vespa/vespalib/util/cpu_usage.h>
#include <vespa/vespalib/util/detect_malloc_impl.h>
#include <vespa/vespalib/util/host_name.h>
#include <vespa/vespalib/util/lambdatask.h>
#include <vespa/vespalib/util/mmap_file_allocator_factory.h>
#include <vespa/vespalib/util/random.h>
#include <vespa/vespalib/util/sequencedtaskexecutor.h>
#include <vespa/vespalib/util/shared_operation_throttler.h>
#include <vespa/vespalib/util/size_literals.h>
#ifdef __linux__
#include <malloc.h>
#endif

#include <sstream>

#include <vespa/log/logf.h>
LOG_SETUP(".proton.server.proton");

using CpuCategory = vespalib::CpuUsage::Category;

using document::DocumentTypeRepo;
using proton::flushengine::PrepareRestartCostsConfig;
using proton::flushengine::SetStrategyResult;
using search::DiskSpaceCalculator;
using search::diskindex::IPostingListCache;
using search::diskindex::PostingListCache;
using search::engine::MonitorReply;
using search::transactionlog::DomainStats;
using searchcorespi::common::get_tracer;
using searchcorespi::common::IResourceUsageProvider;
using searchcorespi::common::ResourceUsage;
using searchcorespi::common::TransientResourceUsage;
using vespa::config::search::core::ProtonConfig;
using vespa::config::search::core::internal::InternalProtonType;
using vespalib::CpuUsage;
using vespalib::FileHeader;
using vespalib::IllegalStateException;
using vespalib::makeLambdaTask;
using vespalib::Slime;
using vespalib::compression::CompressionConfig;
using vespalib::slime::ArrayInserter;
using vespalib::slime::Cursor;

namespace proton {

namespace {

using search::fs4transport::FS4PersistentPacketStreamer;

CompressionConfig::Type convert(InternalProtonType::Packetcompresstype type) {
    switch (type) {
    case InternalProtonType::Packetcompresstype::LZ4:
        return CompressionConfig::LZ4;
    case InternalProtonType::Packetcompresstype::NONE:
        return CompressionConfig::NONE;
    default:
        return CompressionConfig::LZ4;
    }
}

void setBucketCheckSumType(const ProtonConfig& proton) {
    switch (proton.bucketdb.checksumtype) {
    case InternalProtonType::Bucketdb::Checksumtype::LEGACY:
        bucketdb::BucketState::setChecksumType(bucketdb::BucketState::ChecksumType::LEGACY);
        break;
    case InternalProtonType::Bucketdb::Checksumtype::XXHASH64:
        bucketdb::BucketState::setChecksumType(bucketdb::BucketState::ChecksumType::XXHASH64);
        break;
    }
}

void setFS4Compression(const ProtonConfig& proton) {
    FS4PersistentPacketStreamer& fs4(FS4PersistentPacketStreamer::Instance);
    fs4.SetCompressionLimit(proton.packetcompresslimit);
    fs4.SetCompressionLevel(proton.packetcompresslevel);
    fs4.SetCompressionType(convert(proton.packetcompresstype));
}

DiskMemUsageSampler::Config diskMemUsageSamplerConfig(const ProtonConfig& proton, const vespalib::HwInfo& hwInfo) {
    // If user configures disk size to be 0, let proton resample the disk size periodically.
    bool should_resample_disk_capacity = (proton.hwinfo.disk.size == 0);
    return {proton.writefilter.memorylimit,
            proton.writefilter.disklimit,
            proton.writefilter.reservedDiskSpaceFactor,
            proton.writefilter.reservedMemoryFactor,
            AttributeUsageFilterConfig(proton.writefilter.attribute.addressSpaceLimit),
            vespalib::from_s(proton.writefilter.sampleinterval),
            hwInfo,
            should_resample_disk_capacity};
}

uint32_t computeRpcTransportThreads(const ProtonConfig& cfg, const vespalib::HwInfo::Cpu& cpuInfo) {
    bool areSearchAndDocsumAsync = cfg.docsum.async && cfg.search.async;
    return (cfg.rpc.transportthreads > 0) ? cfg.rpc.transportthreads
           : areSearchAndDocsumAsync      ? cpuInfo.cores() / 8
                                          : cpuInfo.cores();
}

struct MetricsUpdateHook : metrics::UpdateHook {
    Proton& self;
    explicit MetricsUpdateHook(Proton& s) : metrics::UpdateHook("proton-hook", 5s), self(s) {}
    void updateMetrics(const MetricLockGuard& guard) override { self.updateMetrics(guard); }
};

const std::string INITIALIZATION_API_PATH = "/state/v1/initialization";
const std::string CUSTOM_COMPONENT_API_PATH = "/state/v1/custom/component";

VESPA_THREAD_STACK_TAG(proton_close_executor);
VESPA_THREAD_STACK_TAG(proton_executor);

void ensureWritableDir(const std::string& dirName) {
    auto           filename = dirName + "/tmp.filesystem.probe";
    vespalib::File probe(filename);
    probe.unlink();
    probe.open(vespalib::File::CREATE);
    probe.write("probe\n", 6, 0);
    probe.close();
    probe.unlink();
}

std::shared_ptr<IPostingListCache> make_posting_list_cache(const ProtonConfig& cfg) {
    int64_t posting_max_bytes = cfg.index.cache.postinglist.maxbytes;
    if (posting_max_bytes == -1) { // Force memory map posting lists, cf. BootstrapConfigManager::update
        posting_max_bytes = 0;
    }
    // Until we support "negative values imply percentage of memory" semantics, implicitly
    // disable cache if someone sets negative values after reading proton.def and making
    // assumptions about how things work...! Otherwise, things will likely explode.
    posting_max_bytes = std::max(posting_max_bytes, INT64_C(0));
    int64_t bitvector_max_bytes = std::max(cfg.index.cache.bitvector.maxbytes, INT64_C(0));
    int64_t posting_lfu_max_element_count =
        std::max(cfg.index.cache.postinglist.lfuSketchMaxElementCount, INT64_C(0));
    int64_t bitvector_lfu_max_element_count =
        std::max(cfg.index.cache.bitvector.lfuSketchMaxElementCount, INT64_C(0));
    PostingListCache::CacheSizingParams params(posting_max_bytes, bitvector_max_bytes,
                                               cfg.index.cache.postinglist.slruProtectedSegmentRatio,
                                               cfg.index.cache.bitvector.slruProtectedSegmentRatio,
                                               posting_lfu_max_element_count, bitvector_lfu_max_element_count);
    return std::make_shared<PostingListCache>(params);
}

ReplayThrottlingPolicy make_replay_throttling_policy(const ProtonConfig::ReplayThrottlingPolicy& cfg,
                                                     const vespalib::HwInfo&                     hw_info) {
    if (cfg.type == ProtonConfig::ReplayThrottlingPolicy::Type::UNLIMITED) {
        return ReplayThrottlingPolicy({});
    }
    vespalib::SharedOperationThrottler::DynamicThrottleParams params;
    params.min_window_size = cfg.minWindowSize;
    params.max_window_size = cfg.maxWindowSize;
    params.window_size_increment = cfg.windowSizeIncrement;
    // TODO factor out this kind of absolute vs. relative calculation; dupe of DocumentStore configuration
    params.resource_usage_soft_limit =
        (cfg.memoryUsageSoftLimitBytes < 0)
            ? (hw_info.memory().sizeBytes() * std::min(INT64_C(50), -cfg.memoryUsageSoftLimitBytes)) / 100L
            : cfg.memoryUsageSoftLimitBytes;
    return ReplayThrottlingPolicy(params);
}

class ProtonResourceUsageProvider : public IResourceUsageProvider {
    const Proton& _proton;

public:
    explicit ProtonResourceUsageProvider(const Proton& proton) noexcept;
    ~ProtonResourceUsageProvider() override;
    ResourceUsage get_resource_usage() const override;
};

ProtonResourceUsageProvider::ProtonResourceUsageProvider(const Proton& proton) noexcept
    : IResourceUsageProvider(), _proton(proton) {
}

ProtonResourceUsageProvider::~ProtonResourceUsageProvider() = default;

ResourceUsage ProtonResourceUsageProvider::get_resource_usage() const {
    return _proton.get_resource_usage();
}

} // namespace

Proton::ProtonFileHeaderContext::ProtonFileHeaderContext(const std::string& creator)
    : _hostName(), _creator(creator), _cluster(), _pid(getpid()) {
    _hostName = vespalib::HostName::get();
    CHECK(!_hostName.empty());
}

Proton::ProtonFileHeaderContext::~ProtonFileHeaderContext() = default;

void Proton::ProtonFileHeaderContext::addTags(vespalib::GenericHeader& header, const std::string& name) const {
    using Tag = vespalib::GenericHeader::Tag;

    search::FileHeaderTk::addVersionTags(header);
    header.putTag(Tag("fileName", name));
    addCreateAndFreezeTime(header);
    header.putTag(Tag("hostName", _hostName));
    header.putTag(Tag("pid", _pid));
    header.putTag(Tag("creator", _creator));
    if (!_cluster.empty()) {
        header.putTag(Tag("cluster", _cluster));
    }
}

void Proton::ProtonFileHeaderContext::setClusterName(const std::string& clusterName, const std::string& baseDir) {
    if (!clusterName.empty()) {
        _cluster = clusterName;
        return;
    }
    // Derive cluster name from base dir.
    size_t cpos(baseDir.rfind('/'));
    if (cpos == std::string::npos) {
        return;
    }
    size_t rpos(baseDir.rfind('/', cpos - 1));
    if (rpos == std::string::npos) {
        return;
    }
    size_t clpos(baseDir.rfind('/', rpos - 1));
    if (clpos == std::string::npos) {
        return;
    }
    if (baseDir.substr(clpos + 1, 8) != "cluster.") {
        return;
    }
    _cluster = baseDir.substr(clpos + 9, rpos - clpos - 9);
}

Proton::Proton(FNET_Transport& transport, const config::ConfigUri& configUri, const std::string& progName,
               vespalib::duration subscribeTimeout)
    : IProtonConfigurerOwner(),
      search::engine::MonitorServer(),
      IDocumentDBOwner(),
      StatusProducer(),
      IPersistenceEngineOwner(),
      ComponentConfigProducer(),
      _cpu_util(),
      _hw_info(),
      _transport(transport),
      _configUri(configUri),
      _mutex(),
      _metricsHook(std::make_unique<MetricsUpdateHook>(*this)),
      _metricsEngine(std::make_unique<MetricsEngine>()),
      _fileHeaderContext(progName),
      _attribute_interlock(std::make_shared<search::attribute::Interlock>()),
      _tls(),
      _persistenceEngine(),
      _attribute_usage_notifier(),
      _documentDBMap(),
      _matchEngine(),
      _summaryEngine(),
      _memoryFlushConfigUpdater(),
      _flushEngine(),
      _diskMemUsageSampler(),
      _prepareRestartHandler(),
      _rpcHooks(),
      _healthAdapter(*this),
      _genericStateHandler(CUSTOM_COMPONENT_API_PATH, *this),
      _initialization_handler(_initialization_status),
      _initialization_bind_token(),
      _initialization_root_token(),
      _customComponentBindToken(),
      _customComponentRootToken(),
      _stateServer(),
      // This executor can only have 1 thread as it is used for
      // serializing startup.
      _executor(1, CpuUsage::wrap(proton_executor, CpuCategory::SETUP)),
      _protonDiskLayout(),
      _protonConfigurer(_executor, *this, _protonDiskLayout),
      _protonConfigFetcher(_transport, configUri, _protonConfigurer, subscribeTimeout),
      _shared_service(),
      _sessionManager(),
      _scheduler(),
      _compile_cache_executor_binding(),
      _queryLimiter(),
      _prefetch_settings(),
      _distributionKey(-1),
      _numThreadsPerSearch(1),
      _isInitializing(true),
      _abortInit(false),
      _initStarted(false),
      _initComplete(false),
      _initDocumentDbsInSequence(false),
      _has_shut_down_config_and_state_components(false),
      _documentDBReferenceRegistry(std::make_shared<DocumentDBReferenceRegistry>()),
      _nodeUpLock(),
      _nodeUp(),
      _posting_list_cache(),
      _lid_space_compaction_job_token_source(std::make_shared<MaintenanceJobTokenSource>()),
      _shared_replay_throttler(vespalib::SharedOperationThrottler::make_unlimited_throttler()),
      _replay_limiter() {
}

BootstrapConfig::SP Proton::init() {
    CHECK(!_initStarted && !_initComplete);
    _initStarted = true;
    _initialization_status.start_initialization();
    _protonConfigFetcher.start();
    auto configSnapshot = _protonConfigurer.getPendingConfigSnapshot();
    CHECK(configSnapshot);
    auto bootstrapConfig = configSnapshot->getBootstrapConfig();
    CHECK(bootstrapConfig);

    return bootstrapConfig;
}

void Proton::init(const BootstrapConfig::SP& configSnapshot) {
    CHECK(_initStarted && !_initComplete);
    const ProtonConfig& protonConfig = configSnapshot->getProtonConfig();
    ensureWritableDir(protonConfig.basedir);
    _replay_limiter = std::make_shared<ReplayLimiter>(std::max(1, protonConfig.replayLimiterConcurrency));
    const vespalib::HwInfo& hwInfo = configSnapshot->getHwInfo();
    _hw_info = hwInfo;
    _numThreadsPerSearch = std::min(hwInfo.cpu().cores(), uint32_t(protonConfig.numthreadspersearch));

    setBucketCheckSumType(protonConfig);
    setFS4Compression(protonConfig);
    _write_filter = std::make_shared<ResourceUsageWriteFilter>(hwInfo);
    _resource_usage_notifier = std::make_shared<ResourceUsageNotifier>(*_write_filter);
    _posting_list_cache = make_posting_list_cache(protonConfig);

    _tls = std::make_unique<TLS>(_configUri.createWithNewId(protonConfig.tlsconfigid), _fileHeaderContext);
    _metricsEngine->addMetricsHook(*_metricsHook);
    _fileHeaderContext.setClusterName(protonConfig.clustername, protonConfig.basedir);
    _matchEngine = std::make_unique<MatchEngine>(protonConfig.numsearcherthreads, getNumThreadsPerSearch(),
                                                 protonConfig.distributionkey, protonConfig.search.async);
    _matchEngine->set_issue_forwarding(protonConfig.forwardIssues);
    _distributionKey = protonConfig.distributionkey;
    _summaryEngine = std::make_unique<SummaryEngine>(protonConfig.numsummarythreads, protonConfig.docsum.async);
    _summaryEngine->set_issue_forwarding(protonConfig.forwardIssues);
    _sessionManager = std::make_unique<matching::SessionManager>(protonConfig.grouping.sessionmanager.maxentries);

    IFlushStrategy::SP         strategy;
    const ProtonConfig::Flush& flush(protonConfig.flush);
    switch (flush.strategy) {
    case ProtonConfig::Flush::Strategy::MEMORY: {
        auto memoryFlush = std::make_shared<MemoryFlush>(
            MemoryFlushConfigUpdater::convertConfig(flush.memory, hwInfo.memory()), vespalib::system_clock::now());
        _memoryFlushConfigUpdater =
            std::make_unique<MemoryFlushConfigUpdater>(memoryFlush, flush.memory, hwInfo.memory());
        _resource_usage_notifier->add_resource_usage_listener(_memoryFlushConfigUpdater.get());
        strategy = memoryFlush;
        break;
    }
    case ProtonConfig::Flush::Strategy::SIMPLE:
    default:
        strategy = std::make_shared<SimpleFlush>();
        break;
    }
    _protonDiskLayout = std::make_unique<ProtonDiskLayout>(_transport, protonConfig.basedir, protonConfig.tlsspec);
    std::filesystem::current_path(std::filesystem::path(protonConfig.basedir));
    vespalib::alloc::MmapFileAllocatorFactory::instance().setup(protonConfig.basedir + "/swapdirs");
    _tls->start(_transport, hwInfo.cpu().cores());
    _flushEngine = std::make_unique<FlushEngine>(
        std::make_shared<flushengine::TlsStatsFactory>(_tls->getTransLogServer()), strategy, flush.maxconcurrent,
        vespalib::from_s(flush.idleinterval), protonConfig.summary.log.maxfilesize);
    _metricsEngine->addExternalMetrics(_summaryEngine->getMetrics());
    _diskMemUsageSampler = std::make_unique<DiskMemUsageSampler>(protonConfig.basedir, *_write_filter,
                                                                 *_resource_usage_notifier, *_flushEngine);
    _diskMemUsageSampler->add_resource_usage_provider(std::make_shared<ProtonResourceUsageProvider>(*this));

    LOGF(debug, "Start proton server with root at {} and cwd at {}", protonConfig.basedir,
         std::filesystem::current_path().string());

    _persistenceEngine = std::make_unique<PersistenceEngine>(*this, *_write_filter, *_resource_usage_notifier,
                                                             protonConfig.visit.defaultserializedsize,
                                                             protonConfig.visit.ignoremaxbytes);
    auto resource_usage_tracker = _persistenceEngine->get_resource_usage_tracker().shared_from_this();
    _attribute_usage_notifier =
        std::make_shared<AttributeUsageNotifier>(_resource_usage_notifier, configSnapshot->initialize_threads());
    _shared_service = std::make_unique<SharedThreadingService>(
        SharedThreadingServiceConfig::make(protonConfig, hwInfo.cpu()), _transport, *_persistenceEngine);
    _scheduler = std::make_unique<ScheduledForwardExecutor>(_transport, _shared_service->shared());
    _diskMemUsageSampler->setConfig(diskMemUsageSamplerConfig(protonConfig, hwInfo), *_scheduler);
    auto replay_throttle_policy = make_replay_throttling_policy(protonConfig.replayThrottlingPolicy, _hw_info);
    if (replay_throttle_policy.get_params()) {
        // Must happen before creating/initializing any document DBs
        _shared_replay_throttler =
            vespalib::SharedOperationThrottler::make_dynamic_throttler(*replay_throttle_policy.get_params());
    } // else: unlimited throttler already set by default

    std::string fileConfigId;
    _compile_cache_executor_binding = vespalib::eval::CompileCache::bind(_shared_service->shared_raw());

    _stateServer = std::make_unique<vespalib::StateServer>(protonConfig.httpport, _healthAdapter,
                                                           _metricsEngine->metrics_producer(), *this, true);
    _initialization_bind_token = _stateServer->repo().bind(INITIALIZATION_API_PATH, _initialization_handler);
    _initialization_root_token = _stateServer->repo().add_root_resource(INITIALIZATION_API_PATH);

    InitializeThreadsCalculator calc(hwInfo.cpu(), protonConfig.basedir, protonConfig.initialize.threads);
    LOGF(info, "Start initializing components: threads={}, configured={}", calc.num_threads(),
         protonConfig.initialize.threads);
    _initDocumentDbsInSequence = (calc.num_threads() == 1);
    _protonConfigurer.applyInitialConfig(calc.threads());

    _prepareRestartHandler = std::make_unique<PrepareRestartHandler>(*_flushEngine);
    RPCHooks::Params rpcParams(*this, protonConfig.rpcport, _configUri, protonConfig.slobrokconfigid,
                               std::max(2u, computeRpcTransportThreads(protonConfig, hwInfo.cpu())));
    _rpcHooks = std::make_unique<RPCHooks>(rpcParams);
    _metricsEngine->addExternalMetrics(_rpcHooks->proto_rpc_adapter_metrics());

    waitForInitDone();
    LOGF(info, "Done initializing components");
    calc.init_done();
    _diskMemUsageSampler->restart(*_scheduler); // Need a resource sample where all document dbs are initialized

    _metricsEngine->start(_configUri);

    // Enable remaining /state/v1/ endpoints
    _stateServer->set_limit_endpoints(false);

    // Add /custom/component endpoint
    _customComponentBindToken = _stateServer->repo().bind(CUSTOM_COMPONENT_API_PATH, _genericStateHandler);
    _customComponentRootToken = _stateServer->repo().add_root_resource(CUSTOM_COMPONENT_API_PATH);

    _executor.sync();
    waitForOnlineState();
    if (replay_throttle_policy.get_params() && (replay_throttle_policy.get_params()->resource_usage_soft_limit > 0)) {
        LOGF(info,
             "Estimated maximum memory usage during transaction log replay was {} bytes. Soft limit was {} bytes",
             _shared_replay_throttler->max_resource_usage(),
             replay_throttle_policy.get_params()->resource_usage_soft_limit);
    }
    _rpcHooks->set_online();

    _flushEngine->start();
    vespalib::duration pruneSessionsInterval =
        vespalib::from_s(protonConfig.grouping.sessionmanager.pruning.interval);
    _sessionPruneHandle = _scheduler->scheduleAtFixedRate(
        makeLambdaTask([&]() {
            _sessionManager->pruneTimedOutSessions(vespalib::steady_clock::now(), _shared_service->shared());
        }),
        pruneSessionsInterval, pruneSessionsInterval);
    _isInitializing = false;
    _protonConfigurer.setAllowReconfig(true);
    _initComplete = true;
    _initialization_status.end_initialization();
}

BootstrapConfig::SP Proton::getActiveConfigSnapshot() const {
    return _protonConfigurer.getActiveConfigSnapshot()->getBootstrapConfig();
}

void Proton::applyConfig(const BootstrapConfig::SP& configSnapshot) {
    // Called by proton executor thread during reconfig.
    const ProtonConfig& protonConfig = configSnapshot->getProtonConfig();
    setFS4Compression(protonConfig);
    _matchEngine->set_issue_forwarding(protonConfig.forwardIssues);
    _summaryEngine->set_issue_forwarding(protonConfig.forwardIssues);
    _attribute_usage_notifier->apply_config(configSnapshot->initialize_threads());

    _queryLimiter.configure(protonConfig.search.memory.limiter.maxthreads,
                            protonConfig.search.memory.limiter.mincoverage,
                            protonConfig.search.memory.limiter.minhits);
    _prefetch_settings.set(make_posting_list_prefetch_params(protonConfig));
    const std::shared_ptr<const DocumentTypeRepo> repo = configSnapshot->getDocumentTypeRepoSP();

    _diskMemUsageSampler->setConfig(diskMemUsageSamplerConfig(protonConfig, configSnapshot->getHwInfo()),
                                    *_scheduler);
    _flushEngine->configure(protonConfig.summary.log.maxfilesize, protonConfig.flush.memory.each.maxmemory,
                            protonConfig.flush.memory.maxmemory);
    if (_memoryFlushConfigUpdater) {
        _memoryFlushConfigUpdater->setConfig(protonConfig.flush.memory);
        _flushEngine->kick();
    }
}

std::shared_ptr<DocumentDBConfigOwner>
Proton::addDocumentDB(const DocTypeName& docTypeName, document::BucketSpace bucketSpace, const std::string& configId,
                      const BootstrapConfig::SP&               bootstrapConfig,
                      const std::shared_ptr<DocumentDBConfig>& documentDBConfig,
                      InitializeThreads                        initializeThreads) {
    try {
        const std::shared_ptr<const DocumentTypeRepo> repo = bootstrapConfig->getDocumentTypeRepoSP();
        const document::DocumentType*                 docType = repo->getDocumentType(docTypeName.getName());
        if (docType != nullptr) {
            LOGF(info, "Add document database: doctypename({}), configid({})", docTypeName.toString(), configId);
            return addDocumentDB(*docType, bucketSpace, bootstrapConfig, documentDBConfig, initializeThreads);
        } else {

            LOGF(warning,
                 "Did not find document type '{}' in the document manager. "
                 "Skipping creating document database for this type",
                 docTypeName.toString());
            return {};
        }
    } catch (const document::DocumentTypeNotFoundException& e) {
        LOGF(warning,
             "Did not find document type '{}' in the document manager. "
             "Skipping creating document database for this type",
             docTypeName.toString());
        return {};
    }
}

Proton::~Proton() {
    CHECK(_initStarted);
    if (!_initComplete) {
        LOGF(warning, "Initialization of proton was halted. Shutdown sequence has been initiated.");
    }
    shutdown_config_fetching_and_state_exposing_components_once();
    _executor.sync();
    if (_matchEngine) {
        _matchEngine->close();
    }
    if (_metricsEngine && _summaryEngine) {
        _metricsEngine->removeExternalMetrics(_summaryEngine->getMetrics());
    }
    if (_summaryEngine) {
        _summaryEngine->close();
    }
    if (_rpcHooks) {
        _rpcHooks->close();
        _metricsEngine->removeExternalMetrics(_rpcHooks->proto_rpc_adapter_metrics());
    }
    if (_memoryFlushConfigUpdater) {
        _resource_usage_notifier->remove_resource_usage_listener(_memoryFlushConfigUpdater.get());
    }
    _sessionPruneHandle.reset();
    if (_diskMemUsageSampler) {
        _diskMemUsageSampler->close();
    }
    if (_attribute_usage_notifier) {
        _attribute_usage_notifier->close();
    }
    _scheduler.reset();
    _executor.shutdown();
    // Drain tasks scheduled on _executor by _rpcHooks using letProtonDo() member function.
    _executor.sync();
    _rpcHooks.reset();
    if (_flushEngine) {
        _flushEngine->close();
    }
    if (_shared_service) {
        _shared_service->sync_all_executors();
    }

    if (!_documentDBMap.empty()) {
        size_t                                              numCores = 4;
        const std::shared_ptr<proton::ProtonConfigSnapshot> pcsp = _protonConfigurer.getActiveConfigSnapshot();
        if (pcsp) {
            const std::shared_ptr<proton::BootstrapConfig> bcp = pcsp->getBootstrapConfig();
            if (bcp) {
                numCores = std::max(bcp->getHwInfo().cpu().cores(), 1u);
            }
        }

        vespalib::ThreadStackExecutor closePool(std::min(_documentDBMap.size(), numCores),
                                                CpuUsage::wrap(proton_close_executor, CpuCategory::SETUP));
        closeDocumentDBs(closePool);
    }
    _sessionManager.reset();
    _documentDBMap.clear();
    _persistenceEngine.reset();
    _tls.reset();
    _compile_cache_executor_binding.reset();
    _shared_service.reset();
    LOGF(debug, "Explicit destructor done");
}

void Proton::shutdown_config_fetching_and_state_exposing_components_once() noexcept {
    if (_has_shut_down_config_and_state_components) {
        return;
    }
    _protonConfigFetcher.close();
    _protonConfigurer.setAllowReconfig(false);
    _executor.sync();
    _customComponentRootToken.reset();
    _customComponentBindToken.reset();
    _initialization_root_token.reset();
    _initialization_bind_token.reset();
    _stateServer.reset();
    if (_metricsEngine) {
        _metricsEngine->removeMetricsHook(*_metricsHook);
        _metricsEngine->stop();
    }
    _has_shut_down_config_and_state_components = true;
}

void Proton::closeDocumentDBs(vespalib::ThreadStackExecutorBase& executor) {
    // Need to extract names first as _documentDBMap is modified while removing.
    std::vector<DocTypeName> docTypes;
    docTypes.reserve(_documentDBMap.size());
    for (const auto& entry : _documentDBMap) {
        docTypes.push_back(entry.first);
    }
    auto tracer = get_tracer();
    auto parent_span = tracer->GetCurrentSpan();
    for (const auto& docTypeName : docTypes) {
        executor.execute(makeLambdaTask([this, docTypeName, parent_span, tracer]() mutable {
            auto scope = tracer->WithActiveSpan(parent_span);
            remove_document_dbs({docTypeName});
        }));
    }
    executor.sync();
}

size_t Proton::getNumDocs() const {
    size_t                              numDocs(0);
    std::shared_lock<std::shared_mutex> guard(_mutex);
    for (const auto& kv : _documentDBMap) {
        numDocs += kv.second->getNumDocs();
    }
    return numDocs;
}

ActiveDocs Proton::getNumActiveDocs() const {
    ActiveDocs                          sum;
    std::shared_lock<std::shared_mutex> guard(_mutex);
    for (const auto& kv : _documentDBMap) {
        sum += kv.second->getNumActiveDocs();
    }
    return sum;
}

search::engine::SearchServer& Proton::get_search_server() {
    return *_matchEngine;
}

search::engine::DocsumServer& Proton::get_docsum_server() {
    return *_summaryEngine;
}

search::engine::MonitorServer& Proton::get_monitor_server() {
    return *this;
}

std::string Proton::getDelayedConfigs() const {
    std::ostringstream                  res;
    bool                                first = true;
    std::shared_lock<std::shared_mutex> guard(_mutex);
    for (const auto& kv : _documentDBMap) {
        if (kv.second->getDelayedConfig()) {
            if (!first) {
                res << ", ";
            }
            first = false;
            res << kv.first.toString();
        }
    }
    return res.str();
}

StatusReport::List Proton::getStatusReports() const {
    StatusReport::List                  reports;
    std::shared_lock<std::shared_mutex> guard(_mutex);
    reports.push_back(StatusReport::SP(_matchEngine->reportStatus()));
    for (const auto& kv : _documentDBMap) {
        reports.push_back(StatusReport::SP(kv.second->reportStatus()));
    }
    return reports;
}

DocumentDB::SP Proton::addDocumentDB(const document::DocumentType& docType, document::BucketSpace bucketSpace,
                                     const BootstrapConfig::SP&               bootstrapConfig,
                                     const std::shared_ptr<DocumentDBConfig>& documentDBConfig,
                                     InitializeThreads                        initializeThreads) {
    // Called by proton executor thread (see ProtonConfigurer), which serializes adding and removing document dbs.
    // _mutex is only held while accessing _documentDBMap. Starting a document db and populating the bucket db can
    // take seconds, and readers like ping() must not be blocked meanwhile.
    const ProtonConfig& config(bootstrapConfig->getProtonConfig());

    DocTypeName docTypeName(docType.getName());
    {
        std::shared_lock<std::shared_mutex> guard(_mutex);
        auto                                it = _documentDBMap.find(docTypeName);
        if (it != _documentDBMap.end()) {
            return it->second;
        }
    }

    std::string db_dir = config.basedir + "/documents/" + docTypeName.toString();
    std::filesystem::create_directory(std::filesystem::path(db_dir)); // Assume parent is created.
    auto config_store = std::make_unique<FileConfigManager>(_transport, db_dir + "/config",
                                                            documentDBConfig->getConfigId(), docTypeName.getName());
    config_store->setProtonConfig(bootstrapConfig->getProtonConfigSP());
    if (!initializeThreads) {
        // If configured value for initialize threads was 0, or we
        // are performing a reconfig after startup has completed, then use
        // 1 thread per document type.
        initializeThreads = std::make_shared<vespalib::ThreadStackExecutor>(1);
    }
    auto ret = DocumentDB::create(config.basedir + "/documents", documentDBConfig, config.tlsspec, _queryLimiter,
                                  _prefetch_settings, docTypeName, bucketSpace, config, *this, *_shared_service,
                                  *_tls->getTransLogServer(), *_metricsEngine, _fileHeaderContext,
                                  _attribute_interlock, std::move(config_store), initializeThreads,
                                  bootstrapConfig->getHwInfo(), _posting_list_cache);
    _initialization_status.addDocumentDBInitializationStatus(ret->get_initialization_status());

    try {
        ret->start();
    } catch (vespalib::Exception& e) {
        LOGF(warning, "Failed to start database for document type '{}'; {}", docTypeName.toString(), e.what());
        return {};
    }
    // Wait for replay done on document dbs added due to reconfigs, since engines are already up and running.
    // Also wait for document db reaching online state if initializing in sequence.
    if (!_isInitializing || _initDocumentDbsInSequence) {
        ret->waitForOnlineState();
    }
    _metricsEngine->addDocumentDBMetrics(ret->getMetrics());
    _metricsEngine->addMetricsHook(ret->getMetricsUpdateHook());
    {
        std::lock_guard<std::shared_mutex> guard(_mutex);
        _documentDBMap[docTypeName] = ret;
    }
    if (_persistenceEngine) {
        // Not allowed to get to service layer to call pause().
        auto persistenceWGuard(_persistenceEngine->get_unique_lock());
        auto persistenceHandler = std::make_shared<PersistenceHandlerProxy>(ret);
        if (!_isInitializing) {
            _persistenceEngine->propagateSavedClusterState(bucketSpace, *persistenceHandler);
            _persistenceEngine->populateInitialBucketDB(persistenceWGuard, bucketSpace, *persistenceHandler);
        }
        // TODO: Fix race with new cluster state setting.
        _persistenceEngine->putHandler(persistenceWGuard, bucketSpace, docTypeName, persistenceHandler);
        ret->set_attribute_usage_listener(
            _attribute_usage_notifier->make_attribute_usage_listener(docTypeName.getName()));
    }
    auto searchHandler = std::make_shared<SearchHandlerProxy>(ret);
    _summaryEngine->putSearchHandler(docTypeName, searchHandler);
    _matchEngine->putSearchHandler(docTypeName, searchHandler);
    auto flushHandler = std::make_shared<FlushHandlerProxy>(ret);
    _flushEngine->putFlushHandler(docTypeName, flushHandler);
    _resource_usage_notifier->add_resource_usage_listener(ret->resource_usage_forwarder());
    _diskMemUsageSampler->add_resource_usage_provider(ret->resource_usage_provider());
    return ret;
}

void Proton::remove_document_dbs(const std::vector<DocTypeName>& doc_type_names) {
    std::vector<std::shared_ptr<DocumentDB>> old_document_dbs;
    {
        std::lock_guard<std::shared_mutex> guard(_mutex);
        for (const auto& doc_type_name : doc_type_names) {
            auto it = _documentDBMap.find(doc_type_name);
            if (it != _documentDBMap.end()) {
                old_document_dbs.emplace_back(it->second);
                _initialization_status.removeDocumentDBInitializationStatus(it->second->get_initialization_status());
                _documentDBMap.erase(it);
            }
        }
    }
    if (old_document_dbs.empty()) {
        return;
    }

    // Remove all entries into document db
    if (_persistenceEngine) {
        {
            // Not allowed to get to service layer to call pause().
            auto persistenceWguard(_persistenceEngine->get_unique_lock());
            for (auto& old : old_document_dbs) {
                auto oldHandler = _persistenceEngine->removeHandler(persistenceWguard, old->getBucketSpace(),
                                                                    old->getDocTypeName());
                if (_initComplete && oldHandler) {
                    // TODO: Fix race with bucket db modifying ops.
                    _persistenceEngine->grabExtraModifiedBuckets(old->getBucketSpace(), *oldHandler);
                }
            }
            _persistenceEngine->destroy_iterators(std::move(persistenceWguard));
        }
    }
    for (const auto& old : old_document_dbs) {
        const auto& doc_type_name = old->getDocTypeName();
        _matchEngine->removeSearchHandler(doc_type_name);
        _summaryEngine->removeSearchHandler(doc_type_name);
        _flushEngine->removeFlushHandler(doc_type_name);
        _metricsEngine->removeMetricsHook(old->getMetricsUpdateHook());
        _metricsEngine->removeDocumentDBMetrics(old->getMetrics());
        _resource_usage_notifier->remove_resource_usage_listener(old->resource_usage_forwarder());
        _diskMemUsageSampler->remove_resource_usage_provider(old->resource_usage_provider());
    }
    // Caller should have removed & drained relevant timer tasks
    for (const auto& old : old_document_dbs) {
        old->close();
    }
}

std::unique_ptr<MonitorReply> Proton::ping(std::unique_ptr<MonitorRequest>, MonitorClient&) {
    auto          reply = std::make_unique<MonitorReply>();
    MonitorReply& ret = *reply;

    BootstrapConfig::SP configSnapshot = getActiveConfigSnapshot();
    const ProtonConfig& protonConfig = configSnapshot->getProtonConfig();
    ret.distribution_key = protonConfig.distributionkey;
    if (_matchEngine->isOnline()) {
        ret.timestamp = 42;
        auto docs = getNumActiveDocs();
        ret.activeDocs = docs.active;
        ret.targetActiveDocs = docs.target_active;
    } else {
        ret.timestamp = 0;
        ret.activeDocs = 0;
        ret.targetActiveDocs = 0; // TODO vekterli hmm... or target anyway ...
    }
    ret.is_blocking_writes = !_write_filter->acceptWriteOperation();
    return reply;
}

SetStrategyResult Proton::trigger_flush2() {
    if (!_flushEngine) {
        return SetStrategyResult();
    }
    return _flushEngine->trigger_flush2();
}

SetStrategyResult Proton::prepare_restart2(uint32_t wait_strategy_id) {
    BootstrapConfig::SP configSnapshot = getActiveConfigSnapshot();
    return _prepareRestartHandler->prepare_restart2(configSnapshot->getProtonConfig(), wait_strategy_id);
}

namespace {

void updateExecutorMetrics(ExecutorMetrics& metrics, const vespalib::ExecutorStats& stats) {
    metrics.update(stats);
}

void updateSessionCacheMetrics(ContentProtonMetrics& metrics, proton::matching::SessionManager& sessionManager) {
    auto searchStats = sessionManager.getSearchStats();
    metrics.sessionCache.search.update(searchStats);

    auto groupingStats = sessionManager.getGroupingStats();
    metrics.sessionCache.grouping.update(groupingStats);
}

} // namespace

void Proton::updateMetrics(const metrics::MetricLockGuard&) {
    {
        ContentProtonMetrics& metrics = _metricsEngine->root();
        metrics.configGeneration.set(getConfigGeneration());
        auto tls = _tls->getTransLogServer();
        if (tls) {
            metrics.transactionLog.update(tls->getDomainStats());
        }

        const auto& usage_filter = *_write_filter;
        auto        dm_metrics = _resource_usage_notifier->get_metrics();
        metrics.resourceUsage.disk.set(dm_metrics.reported_disk_usage());
        metrics.resourceUsage.disk_usage.total.set(dm_metrics.total_disk_usage());
        metrics.resourceUsage.disk_usage.total_util.set(dm_metrics.total_disk_utilization());
        metrics.resourceUsage.disk_usage.transient.set(dm_metrics.transient_disk_usage());
        metrics.resourceUsage.disk_usage.reserved.set(dm_metrics.reserved_disk_space());
        metrics.resourceUsage.disk_usage.used_and_reserved.set(
            dm_metrics.non_transient_disk_usage_and_reserved_disk_space());

        metrics.resourceUsage.memory.set(dm_metrics.reported_memory_usage());
        metrics.resourceUsage.memory_usage.total.set(dm_metrics.total_memory_usage());
        metrics.resourceUsage.memory_usage.total_util.set(dm_metrics.total_memory_utilization());
        metrics.resourceUsage.memory_usage.transient.set(dm_metrics.transient_memory_usage());
        metrics.resourceUsage.memory_usage.reserved.set(dm_metrics.reserved_memory());
        metrics.resourceUsage.memory_usage.used_and_reserved.set(
            dm_metrics.non_transient_memory_usage_and_reserved_memory());

        metrics.resourceUsage.openFileDescriptors.set(FastOS_File::count_open_files());
        metrics.resourceUsage.feedingBlocked.set((usage_filter.acceptWriteOperation() ? 0.0 : 1.0));
#ifdef __linux__
        static const auto malloc_impl = vespalib::detect_malloc_impl();
        // Only dump mallinfo if we _know_ that the underlying malloc implementation
        // supports it. We can't tell this for sure with LibcOrUnknown because of the
        // "unknown" aspect of it. It _could_ be Bob's Artisan Home-Brewed Malloc(tm).
        // Using a custom (non-glibc) malloc implementation that does _not_ have mallinfo()
        // and then calling it may trigger internal glibc malloc heap/arena init code, as
        // glibc erroneously believes malloc is being bootstrapped by the main thread.
        if (malloc_impl == vespalib::MallocImpl::VespaMalloc) {
#if __GLIBC_PREREQ(2, 33)
            struct mallinfo2 mallocInfo = mallinfo2();
            metrics.resourceUsage.mallocArena.set(mallocInfo.arena);
#else
            struct mallinfo mallocInfo = mallinfo();
            // Vespamalloc reports arena in 1M blocks as an 'int' is too small.
            // If we use something else than vespamalloc this must be changed.
            metrics.resourceUsage.mallocArena.set(uint64_t(mallocInfo.arena) * 1_Mi);
#endif
        } else {
            metrics.resourceUsage.mallocArena.set(UINT64_C(0));
        }
#else
        metrics.resourceUsage.mallocArena.set(UINT64_C(0));
#endif
        auto cpu_util = _cpu_util.get_util();
        metrics.resourceUsage.cpu_util.setup.set(cpu_util[CpuCategory::SETUP]);
        metrics.resourceUsage.cpu_util.read.set(cpu_util[CpuCategory::READ]);
        metrics.resourceUsage.cpu_util.write.set(cpu_util[CpuCategory::WRITE]);
        metrics.resourceUsage.cpu_util.compact.set(cpu_util[CpuCategory::COMPACT]);
        metrics.resourceUsage.cpu_util.other.set(cpu_util[CpuCategory::OTHER]);
        updateSessionCacheMetrics(metrics, session_manager());
    }
    {
        ContentProtonMetrics::ProtonExecutorMetrics& metrics = _metricsEngine->root().executor;
        updateExecutorMetrics(metrics.proton, _executor.getStats());
        if (_flushEngine) {
            updateExecutorMetrics(metrics.flush, _flushEngine->getExecutorStats());
        }
        if (_matchEngine) {
            updateExecutorMetrics(metrics.match, _matchEngine->getExecutorStats());
        }
        if (_summaryEngine) {
            updateExecutorMetrics(metrics.docsum, _summaryEngine->getExecutorStats());
        }
        if (_shared_service) {
            metrics.shared.update(_shared_service->shared().getStats());
            metrics.field_writer.update(_shared_service->field_writer().getStats());
        }
    }
    if (_posting_list_cache) {
        _metricsEngine->root().index.cache.postinglist.update_metrics(_posting_list_cache->get_stats());
        _metricsEngine->root().index.cache.bitvector.update_metrics(_posting_list_cache->get_bitvector_stats());
    }
}

void Proton::waitForInitDone() {
    std::shared_lock<std::shared_mutex> guard(_mutex);
    for (const auto& kv : _documentDBMap) {
        kv.second->waitForInitDone();
    }
}

void Proton::waitForOnlineState() {
    std::shared_lock<std::shared_mutex> guard(_mutex);
    for (const auto& kv : _documentDBMap) {
        kv.second->waitForOnlineState();
    }
}

void Proton::getComponentConfig(Consumer& consumer) {
    _protonConfigurer.getComponentConfig().getComponentConfig(consumer);
    std::vector<DocumentDB::SP> dbs;
    {
        std::shared_lock<std::shared_mutex> guard(_mutex);
        for (const auto& kv : _documentDBMap) {
            dbs.push_back(kv.second);
        }
    }
    for (const auto& docDb : dbs) {
        std::string name("proton.documentdb.");
        name.append(docDb->getDocTypeName().getName());
        int64_t gen = docDb->getActiveGeneration();
        if (docDb->getDelayedConfig()) {
            consumer.add(Config(name, gen, "has delayed attribute aspect change in config"));
        } else {
            consumer.add(Config(name, gen));
        }
    }
}

int64_t Proton::getConfigGeneration() {
    return _protonConfigurer.getActiveConfigSnapshot()->getBootstrapConfig()->getGeneration();
}

bool Proton::updateNodeUp(BucketSpace bucketSpace, bool nodeUpInBucketSpace) {
    std::lock_guard guard(_nodeUpLock);
    if (nodeUpInBucketSpace) {
        _nodeUp.insert(bucketSpace);
    } else {
        _nodeUp.erase(bucketSpace);
    }
    return !_nodeUp.empty();
}

void Proton::setClusterState(BucketSpace bucketSpace, const storage::spi::ClusterState& calc) {
    // forward info sent by cluster controller to persistence engine
    // about whether node is supposed to be up or not.  Match engine
    // needs to know this in order to stop serving queries.
    bool nodeUpInBucketSpace(calc.nodeUp()); // TODO rename calculator function to imply bucket space affinity
    bool nodeRetired = calc.nodeRetired();
    bool nodeMaintenance = calc.nodeMaintenance();
    bool nodeUp = updateNodeUp(bucketSpace, nodeUpInBucketSpace);
    _matchEngine->setNodeUp(nodeUp);
    _matchEngine->setNodeMaintenance(nodeMaintenance); // Note: _all_ bucket spaces in maintenance
    if (_memoryFlushConfigUpdater) {
        _memoryFlushConfigUpdater->set_node_retired_or_maintenance(nodeRetired || nodeMaintenance);
    }
}

namespace {

const std::string MATCH_ENGINE = "matchengine";
const std::string DOCUMENT_DB = "documentdb";
const std::string FLUSH_ENGINE = "flushengine";
const std::string TLS_NAME = "tls";
const std::string RESOURCE_USAGE = "resourceusage";
const std::string THREAD_POOLS = "threadpools";
const std::string HW_INFO = "hwinfo";
const std::string SESSION = "session";
const std::string CACHE_NAME = "cache";
const std::string MALLOC_INFO = "mallocinfo";

struct StateExplorerProxy : vespalib::StateExplorer {
    const StateExplorer& explorer;
    explicit StateExplorerProxy(const StateExplorer& explorer_in) : explorer(explorer_in) {}
    void get_state(const vespalib::slime::Inserter& inserter, bool full) const override {
        explorer.get_state(inserter, full);
    }
    std::vector<std::string> get_children_names() const override { return explorer.get_children_names(); }
    std::unique_ptr<vespalib::StateExplorer> get_child(std::string_view name) const override {
        return explorer.get_child(name);
    }
};

struct DocumentDBMapExplorer : vespalib::StateExplorer {
    using DocumentDBMap = std::map<DocTypeName, DocumentDB::SP>;
    const DocumentDBMap& documentDBMap;
    std::shared_mutex&   mutex;
    DocumentDBMapExplorer(const DocumentDBMap& documentDBMap_in, std::shared_mutex& mutex_in)
        : documentDBMap(documentDBMap_in), mutex(mutex_in) {}
    void get_state(const vespalib::slime::Inserter&, bool) const override {}
    std::vector<std::string> get_children_names() const override {
        std::shared_lock<std::shared_mutex> guard(mutex);
        std::vector<std::string>            names;
        for (const auto& item : documentDBMap) {
            names.push_back(item.first.getName());
        }
        return names;
    }
    std::unique_ptr<vespalib::StateExplorer> get_child(std::string_view name) const override {
        std::shared_lock<std::shared_mutex> guard(mutex);
        auto                                result = documentDBMap.find(DocTypeName(std::string(name)));
        if (result == documentDBMap.end()) {
            return {};
        }
        return std::make_unique<DocumentDBExplorer>(result->second);
    }
};

void insert_cache_stats(Cursor& object, const vespalib::CacheStats& stats) {
    object.setLong("hits", stats.hits);
    object.setLong("misses", stats.misses);
    object.setLong("elements", stats.elements);
    object.setLong("memory_used", stats.memory_used);
    object.setLong("lookups", stats.lookups());
}

class CacheExplorer : public vespalib::StateExplorer {
    const IPostingListCache& _posting_list_cache;

public:
    CacheExplorer(const IPostingListCache& posting_list_cache) noexcept;
    ~CacheExplorer() override;
    void get_state(const vespalib::slime::Inserter& inserter, bool full) const override;
};

CacheExplorer::CacheExplorer(const IPostingListCache& posting_list_cache) noexcept
    : _posting_list_cache(posting_list_cache) {
}

CacheExplorer::~CacheExplorer() = default;

void CacheExplorer::get_state(const vespalib::slime::Inserter& inserter, bool full) const {
    auto& object = inserter.insertObject();
    if (full) {
        insert_cache_stats(object.setObject("postinglist"), _posting_list_cache.get_stats());
        insert_cache_stats(object.setObject("bitvector"), _posting_list_cache.get_bitvector_stats());
    }
}

} // namespace

void Proton::get_state(const vespalib::slime::Inserter&, bool) const {
}

std::vector<std::string> Proton::get_children_names() const {
    return {DOCUMENT_DB, THREAD_POOLS,   MATCH_ENGINE, FLUSH_ENGINE, TLS_NAME,
            HW_INFO,     RESOURCE_USAGE, SESSION,      CACHE_NAME,   MALLOC_INFO};
}

std::unique_ptr<vespalib::StateExplorer> Proton::get_child(std::string_view name) const {
    if (name == MATCH_ENGINE && _matchEngine) {
        return std::make_unique<StateExplorerProxy>(*_matchEngine);
    } else if (name == DOCUMENT_DB) {
        return std::make_unique<DocumentDBMapExplorer>(_documentDBMap, _mutex);
    } else if (name == FLUSH_ENGINE && _flushEngine) {
        auto                      proton_config = getActiveConfigSnapshot()->getProtonConfigSP();
        const auto&               cfg = proton_config->flush.preparerestart;
        PrepareRestartCostsConfig prepare_restart_costs_config(cfg.replaycost, cfg.replayoperationcost, cfg.writecost,
                                                               cfg.readcost);
        return std::make_unique<FlushEngineExplorer>(*_flushEngine, prepare_restart_costs_config);
    } else if (name == TLS_NAME && _tls) {
        return std::make_unique<search::transactionlog::TransLogServerExplorer>(_tls->getTransLogServer());
    } else if (name == RESOURCE_USAGE && _diskMemUsageSampler && _persistenceEngine) {
        return std::make_unique<ResourceUsageExplorer>(*_resource_usage_notifier,
                                                       _persistenceEngine->get_resource_usage_tracker());
    } else if (name == THREAD_POOLS) {
        return std::make_unique<ProtonThreadPoolsExplorer>(
            (_shared_service) ? &_shared_service->shared() : nullptr,
            (_matchEngine) ? &_matchEngine->get_executor() : nullptr,
            (_summaryEngine) ? &_summaryEngine->get_executor() : nullptr,
            (_flushEngine) ? &_flushEngine->get_executor() : nullptr, &_executor,
            (_shared_service) ? &_shared_service->field_writer() : nullptr);

    } else if (name == HW_INFO) {
        return std::make_unique<HwInfoExplorer>(_hw_info);
    } else if (name == SESSION) {
        return std::make_unique<matching::SessionManagerExplorer>(*_sessionManager);
    } else if (name == CACHE_NAME && _posting_list_cache &&
               (_posting_list_cache->enabled_for_posting_lists() || _posting_list_cache->enabled_for_bitvectors()))
    {
        return std::make_unique<CacheExplorer>(*_posting_list_cache);
    } else if (name == MALLOC_INFO) {
        return std::make_unique<MallocInfoExplorer>();
    }
    return {};
}

std::shared_ptr<IDocumentDBReferenceRegistry> Proton::getDocumentDBReferenceRegistry() const {
    return _documentDBReferenceRegistry;
}

matching::SessionManager& Proton::session_manager() {
    return *_sessionManager;
}

std::shared_ptr<MaintenanceJobTokenSource> Proton::get_lid_space_compaction_job_token_source() {
    return _lid_space_compaction_job_token_source;
}

std::shared_ptr<vespalib::SharedOperationThrottler> Proton::shared_replay_throttler() const {
    return _shared_replay_throttler;
}

std::shared_ptr<ReplayLimiter> Proton::replay_limiter() const noexcept {
    return _replay_limiter;
}

storage::spi::PersistenceProvider& Proton::getPersistence() {
    return *_persistenceEngine;
}

metrics::MetricManager& Proton::getMetricManager() {
    return _metricsEngine->getManager();
}

ResourceUsage Proton::get_resource_usage() const {
    // Two directories, "n0" and "n0/documents" and transaction log.
    auto size_on_disk =
        DiskSpaceCalculator::directory_placeholder_size() * 2 + _tls->getTransLogServer()->get_size_on_disk();
    return ResourceUsage{TransientResourceUsage{}, size_on_disk};
}

} // namespace proton
