// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.config.server;

import ai.vespa.http.DomainName;
import ai.vespa.http.HttpURL;
import ai.vespa.http.HttpURL.Query;
import ai.vespa.http.HttpURL.Scheme;
import com.yahoo.cloud.config.ConfigserverConfig;
import com.yahoo.collections.Pair;
import com.yahoo.component.Version;
import com.yahoo.component.annotation.Inject;
import com.yahoo.component.provider.ComponentRegistry;
import com.yahoo.concurrent.UncheckedTimeoutException;
import com.yahoo.config.FileReference;
import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.application.api.ApplicationMetaData;
import com.yahoo.config.application.api.DeployLogger;
import com.yahoo.config.model.api.ServiceInfo;
import com.yahoo.config.model.application.provider.BaseDeployLogger;
import com.yahoo.config.provision.ActivationContext;
import com.yahoo.config.provision.ApplicationId;
import com.yahoo.config.provision.ApplicationLockException;
import com.yahoo.config.provision.ApplicationTransaction;
import com.yahoo.config.provision.ClusterHosts;
import com.yahoo.config.provision.ClusterSpec;
import com.yahoo.config.provision.DeploymentConfigStore;
import com.yahoo.config.provision.EndpointsChecker;
import com.yahoo.config.provision.EndpointsChecker.Availability;
import com.yahoo.config.provision.EndpointsChecker.Endpoint;
import com.yahoo.config.provision.EndpointsChecker.HealthCheckerProvider;
import com.yahoo.config.provision.HostFilter;
import com.yahoo.config.provision.HostSpec;
import com.yahoo.config.provision.InfraDeployer;
import com.yahoo.config.provision.NodeSuspensionProvider;
import com.yahoo.config.provision.ParentHostUnavailableException;
import com.yahoo.config.provision.Provisioner;
import com.yahoo.config.provision.SystemName;
import com.yahoo.config.provision.TenantName;
import com.yahoo.config.provision.Zone;
import com.yahoo.config.provision.exception.ActivationConflictException;
import com.yahoo.container.jdisc.HttpResponse;
import com.yahoo.docproc.jdisc.metric.NullMetric;
import com.yahoo.io.IOUtils;
import com.yahoo.jdisc.Metric;
import com.yahoo.path.Path;
import com.yahoo.slime.Slime;
import com.yahoo.transaction.NestedTransaction;
import com.yahoo.transaction.Transaction;
import com.yahoo.vespa.config.server.application.ActiveTokenFingerprints;
import com.yahoo.vespa.config.server.application.ActiveTokenFingerprints.Token;
import com.yahoo.vespa.config.server.application.ActiveTokenFingerprintsClient;
import com.yahoo.vespa.config.server.application.Application;
import com.yahoo.vespa.config.server.application.ApplicationCuratorDatabase;
import com.yahoo.vespa.config.server.application.ApplicationData;
import com.yahoo.vespa.config.server.application.ApplicationReindexing;
import com.yahoo.vespa.config.server.application.ApplicationVersions;
import com.yahoo.vespa.config.server.application.ClusterReindexing;
import com.yahoo.vespa.config.server.application.ClusterReindexingStatusClient;
import com.yahoo.vespa.config.server.application.CompressedApplicationInputStream;
import com.yahoo.vespa.config.server.application.ConfigConvergenceChecker;
import com.yahoo.vespa.config.server.application.ConfigStateChecker;
import com.yahoo.vespa.config.server.application.DefaultClusterReindexingStatusClient;
import com.yahoo.vespa.config.server.application.FileDistributionStatus;
import com.yahoo.vespa.config.server.application.HttpProxy;
import com.yahoo.vespa.config.server.application.PendingRestarts;
import com.yahoo.vespa.config.server.application.TenantApplications;
import com.yahoo.vespa.config.server.deploy.DeployHandlerLogger;
import com.yahoo.vespa.config.server.deploy.Deployment;
import com.yahoo.vespa.config.server.deploy.InfraDeployerProvider;
import com.yahoo.vespa.config.server.filedistribution.FileDirectory;
import com.yahoo.vespa.config.server.host.HostRegistry;
import com.yahoo.vespa.config.server.http.HttpErrorResponse;
import com.yahoo.vespa.config.server.http.InternalServerException;
import com.yahoo.vespa.config.server.http.LogRetriever;
import com.yahoo.vespa.config.server.http.SecretStoreValidator;
import com.yahoo.vespa.config.server.http.SimpleHttpFetcher;
import com.yahoo.vespa.config.server.http.TesterClient;
import com.yahoo.vespa.config.server.http.v2.PrepareAndActivateResult;
import com.yahoo.vespa.config.server.http.v2.PrepareResult;
import com.yahoo.vespa.config.server.http.v2.response.DeploymentMetricsResponse;
import com.yahoo.vespa.config.server.http.v2.response.SearchNodeMetricsResponse;
import com.yahoo.vespa.config.server.metrics.ClusterDeploymentMetricsRetriever;
import com.yahoo.vespa.config.server.metrics.DeploymentMetricsRetriever;
import com.yahoo.vespa.config.server.metrics.SearchNodeMetricsRetriever;
import com.yahoo.vespa.config.server.provision.DeploymentConfigStoreProvider;
import com.yahoo.vespa.config.server.provision.HostProvisionerProvider;
import com.yahoo.vespa.config.server.session.LocalSession;
import com.yahoo.vespa.config.server.session.PrepareParams;
import com.yahoo.vespa.config.server.session.RemoteSession;
import com.yahoo.vespa.config.server.session.Session;
import com.yahoo.vespa.config.server.session.SessionRepository;
import com.yahoo.vespa.config.server.session.SilentDeployLogger;
import com.yahoo.vespa.config.server.tenant.ApplicationRolesStore;
import com.yahoo.vespa.config.server.tenant.ContainerEndpointsCache;
import com.yahoo.vespa.config.server.tenant.EndpointCertificateMetadataStore;
import com.yahoo.vespa.config.server.tenant.Tenant;
import com.yahoo.vespa.config.server.tenant.TenantMetaData;
import com.yahoo.vespa.config.server.tenant.TenantRepository;
import com.yahoo.vespa.curator.Curator;
import com.yahoo.vespa.curator.Lock;
import com.yahoo.vespa.curator.stats.LockStats;
import com.yahoo.vespa.curator.stats.ThreadLockStats;
import com.yahoo.vespa.defaults.Defaults;
import com.yahoo.vespa.flags.FlagSource;
import com.yahoo.vespa.flags.InMemoryFlagSource;
import com.yahoo.yolean.Exceptions;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static com.yahoo.config.model.api.container.ContainerServiceType.CONTAINER;
import static com.yahoo.jdisc.Response.Status.SERVICE_UNAVAILABLE;
import static com.yahoo.config.model.api.container.ContainerServiceType.LOGSERVER_CONTAINER;
import static com.yahoo.vespa.config.server.application.ConfigConvergenceChecker.ServiceListResponse;
import static com.yahoo.vespa.config.server.application.ConfigConvergenceChecker.ServiceResponse;
import static com.yahoo.vespa.config.server.filedistribution.FileDistributionUtil.fileReferenceExistsOnDisk;
import static com.yahoo.vespa.config.server.filedistribution.FileDistributionUtil.getFileReferencesOnDisk;
import static com.yahoo.vespa.config.server.tenant.TenantRepository.HOSTED_VESPA_TENANT;
import static com.yahoo.vespa.curator.Curator.CompletionWaiter;
import static com.yahoo.yolean.Exceptions.uncheck;
import static java.nio.file.Files.readAttributes;
import static java.util.logging.Level.INFO;

/**
 * The API for managing applications.
 *
 * @author bratseth
 */
// TODO: Move logic for dealing with applications here from the HTTP layer and make this the persistent component
//       owning the rest of the state
public class ApplicationRepository implements com.yahoo.config.provision.Deployer {

    private static final Logger log = Logger.getLogger(ApplicationRepository.class.getName());

    private final AtomicBoolean bootstrapping = new AtomicBoolean(true);

    public final TenantRepository tenantRepository;
    private final Optional<Provisioner> hostProvisioner;
    private final Optional<DeploymentConfigStore> deploymentConfigStore;
    private final Optional<InfraDeployer> infraDeployer;
    private final ConfigConvergenceChecker convergeChecker;
    private final ConfigStateChecker configStateChecker;
    private final HttpProxy httpProxy;
    private final EndpointsChecker endpointsChecker;
    private final Clock clock;
    private final ConfigserverConfig configserverConfig;
    private final FileDistributionStatus fileDistributionStatus = new FileDistributionStatus();
    private final LogRetriever logRetriever;
    private final TesterClient testerClient;
    private final Metric metric;
    private final SecretStoreValidator secretStoreValidator;
    private final ClusterReindexingStatusClient clusterReindexingStatusClient;
    private final ActiveTokenFingerprints activeTokenFingerprints;
    private final FlagSource flagSource;
    private final DeploymentMetricsRetriever deploymentMetricsRetriever;

    @Inject
    public ApplicationRepository(TenantRepository tenantRepository,
                                 HostProvisionerProvider hostProvisionerProvider,
                                 DeploymentConfigStoreProvider deploymentConfigStoreProvider,
                                 InfraDeployerProvider infraDeployerProvider,
                                 ConfigConvergenceChecker configConvergenceChecker,
                                 ConfigStateChecker configStateChecker,
                                 HttpProxy httpProxy,
                                 ConfigserverConfig configserverConfig,
                                 TesterClient testerClient,
                                 HealthCheckerProvider healthCheckers,
                                 Metric metric,
                                 FlagSource flagSource,
                                 ComponentRegistry<NodeSuspensionProvider> nodeSuspensionProviders) {
        this(tenantRepository,
             hostProvisionerProvider.getHostProvisioner(),
             deploymentConfigStoreProvider.getStore(),
             infraDeployerProvider.getInfraDeployer(),
             configConvergenceChecker,
             configStateChecker,
             httpProxy,
             EndpointsChecker.of(healthCheckers.getHealthChecker()),
             configserverConfig,
             new LogRetriever(),
             Clock.systemUTC(),
             testerClient,
             metric,
             new SecretStoreValidator(),
             new DefaultClusterReindexingStatusClient(),
             new ActiveTokenFingerprintsClient(),
             flagSource,
             new DeploymentMetricsRetriever(new ClusterDeploymentMetricsRetriever(),
                     nodeSuspensionProvider(nodeSuspensionProviders)));
    }

    private static NodeSuspensionProvider nodeSuspensionProvider(ComponentRegistry<NodeSuspensionProvider> registry) {
        var providers = registry.allComponents();
        if (providers.size() > 1) {
            String providerDescriptions = providers.stream()
                    .map(provider -> provider.getClass().getName())
                    .collect(Collectors.joining(", "));
            throw new IllegalArgumentException("Multiple NodeSuspensionProvider components registered: " + providerDescriptions);
        }
        return providers.isEmpty() ? NodeSuspensionProvider.EMPTY : providers.get(0);
    }

    private ApplicationRepository(TenantRepository tenantRepository,
                                  Optional<Provisioner> hostProvisioner,
                                  Optional<DeploymentConfigStore> deploymentConfigStore,
                                  Optional<InfraDeployer> infraDeployer,
                                  ConfigConvergenceChecker configConvergenceChecker,
                                  ConfigStateChecker configStateChecker,
                                  HttpProxy httpProxy,
                                  EndpointsChecker endpointsChecker,
                                  ConfigserverConfig configserverConfig,
                                  LogRetriever logRetriever,
                                  Clock clock,
                                  TesterClient testerClient,
                                  Metric metric,
                                  SecretStoreValidator secretStoreValidator,
                                  ClusterReindexingStatusClient clusterReindexingStatusClient,
                                  ActiveTokenFingerprints activeTokenFingerprints,
                                  FlagSource flagSource,
                                  DeploymentMetricsRetriever deploymentMetricsRetriever) {
        this.tenantRepository = Objects.requireNonNull(tenantRepository);
        this.hostProvisioner = Objects.requireNonNull(hostProvisioner);
        this.deploymentConfigStore = Objects.requireNonNull(deploymentConfigStore);
        this.infraDeployer = Objects.requireNonNull(infraDeployer);
        this.convergeChecker = Objects.requireNonNull(configConvergenceChecker);
        this.configStateChecker = Objects.requireNonNull(configStateChecker);
        this.httpProxy = Objects.requireNonNull(httpProxy);
        this.endpointsChecker = Objects.requireNonNull(endpointsChecker);
        this.configserverConfig = Objects.requireNonNull(configserverConfig);
        this.logRetriever = Objects.requireNonNull(logRetriever);
        this.clock = Objects.requireNonNull(clock);
        this.testerClient = Objects.requireNonNull(testerClient);
        this.metric = Objects.requireNonNull(metric);
        this.secretStoreValidator = Objects.requireNonNull(secretStoreValidator);
        this.clusterReindexingStatusClient = Objects.requireNonNull(clusterReindexingStatusClient);
        this.activeTokenFingerprints = Objects.requireNonNull(activeTokenFingerprints);
        this.flagSource = flagSource;
        this.deploymentMetricsRetriever = Objects.requireNonNull(deploymentMetricsRetriever);
    }

    // Should be used by tests only (first constructor in this class makes sure we use injectable components where possible)
    public static class Builder {
        private TenantRepository tenantRepository;
        private HttpProxy httpProxy = new HttpProxy(new SimpleHttpFetcher(Duration.ofSeconds(30)));
        private EndpointsChecker endpointsChecker = __ -> { throw new UnsupportedOperationException(); };
        private Clock clock = Clock.systemUTC();
        private ConfigserverConfig configserverConfig = new ConfigserverConfig.Builder().build();
        private LogRetriever logRetriever = new LogRetriever();
        private TesterClient testerClient = new TesterClient();
        private Metric metric = new NullMetric();
        private SecretStoreValidator secretStoreValidator = new SecretStoreValidator();
        private FlagSource flagSource = new InMemoryFlagSource();
        private ConfigConvergenceChecker configConvergenceChecker = null;
        private ConfigStateChecker configStateChecker = new ConfigStateChecker();
        private Map<String, List<Token>> activeTokens = Map.of();
        private Optional<DeploymentConfigStore> deploymentConfigStore = Optional.empty();

        public Builder withTenantRepository(TenantRepository tenantRepository) {
            this.tenantRepository = tenantRepository;
            return this;
        }

        public Builder withClock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public Builder withHttpProxy(HttpProxy httpProxy) {
            this.httpProxy = httpProxy;
            return this;
        }

        public Builder withConfigserverConfig(ConfigserverConfig configserverConfig) {
            this.configserverConfig = configserverConfig;
            return this;
        }

        public Builder withLogRetriever(LogRetriever logRetriever) {
            this.logRetriever = logRetriever;
            return this;
        }

        public Builder withTesterClient(TesterClient testerClient) {
            this.testerClient = testerClient;
            return this;
        }

        public Builder withFlagSource(FlagSource flagSource) {
            this.flagSource = flagSource;
            return this;
        }

        public Builder withMetric(Metric metric) {
            this.metric = metric;
            return this;
        }

        public Builder withSecretStoreValidator(SecretStoreValidator secretStoreValidator) {
            this.secretStoreValidator = secretStoreValidator;
            return this;
        }

        public Builder withConfigConvergenceChecker(ConfigConvergenceChecker configConvergenceChecker) {
            this.configConvergenceChecker = configConvergenceChecker;
            return this;
        }
        
        public Builder withConfigStateChecker(ConfigStateChecker configStateChecker) {
            this.configStateChecker = configStateChecker;
            return this;
        }

        public Builder withEndpointsChecker(EndpointsChecker endpointsChecker) {
            this.endpointsChecker = endpointsChecker;
            return this;
        }

        public Builder withActiveTokens(Map<String, List<Token>> tokens) {
            this.activeTokens = tokens;
            return this;
        }

        public Builder withDeploymentConfigStore(Optional<DeploymentConfigStore> deploymentConfigStore) {
            this.deploymentConfigStore = deploymentConfigStore;
            return this;
        }

        public ApplicationRepository build() {
            return new ApplicationRepository(tenantRepository,
                                             tenantRepository.hostProvisionerProvider().getHostProvisioner(),
                                             deploymentConfigStore,
                                             InfraDeployerProvider.empty().getInfraDeployer(),
                                             configConvergenceChecker == null ? new ConfigConvergenceChecker() : configConvergenceChecker,
                                             configStateChecker,
                                             httpProxy,
                                             endpointsChecker,
                                             configserverConfig,
                                             logRetriever,
                                             clock,
                                             testerClient,
                                             metric,
                                             secretStoreValidator,
                                             ClusterReindexingStatusClient.DUMMY_INSTANCE,
                                             __ -> activeTokens,
                                             flagSource,
                                             new DeploymentMetricsRetriever(new ClusterDeploymentMetricsRetriever(),
                                                                            NodeSuspensionProvider.EMPTY));
        }

    }

    public Metric metric() {
        return metric;
    }

    // ---------------- Deploying ----------------------------------------------------------------

    @Override
    public boolean bootstrapping() {
        return bootstrapping.get();
    }

    public void bootstrappingDone() {
        bootstrapping.set(false);
    }

    public PrepareResult prepare(long sessionId, PrepareParams prepareParams) {
        DeployHandlerLogger logger = DeployHandlerLogger.fromPrepareParams(prepareParams);
        Deployment deployment = prepare(sessionId, prepareParams, logger);
        return new PrepareResult(sessionId, deployment.configChangeActions(), logger);
    }

    private Deployment prepare(long sessionId, PrepareParams prepareParams, DeployHandlerLogger logger) {
        Tenant tenant = getTenant(prepareParams.getApplicationId());
        Session session = validateThatLocalSessionIsNotActive(tenant, sessionId);
        Deployment deployment = Deployment.unprepared(session, this, hostProvisioner, deploymentConfigStore, prepareParams, logger, clock);
        deployment.prepare();
        log.log(Level.INFO, TenantRepository.logPre(prepareParams.getApplicationId()) + "Session " + sessionId + " prepared successfully. ");
        return deployment;
    }

    public PrepareAndActivateResult prepareAndActivate(CompressedApplicationInputStream in, PrepareParams prepareParams) {
        DeployHandlerLogger logger = DeployHandlerLogger.fromPrepareParams(prepareParams);
        File tempDir = uncheck(() -> Files.createTempDirectory("deploy")).toFile();
        ThreadLockStats threadLockStats = LockStats.getForCurrentThread();
        PrepareAndActivateResult result;
        try {
            threadLockStats.startRecording("deploy of " + prepareParams.getApplicationId().serializedForm());
            result = prepareAndActivate(decompressApplication(in, tempDir), prepareParams, logger);
        } finally {
            threadLockStats.stopRecording();
            cleanupTempDirectory(tempDir, logger);
        }
        return result;
    }

    public PrepareAndActivateResult prepareAndActivate(File applicationPackage, PrepareParams prepareParams) {
        return prepareAndActivate(applicationPackage, prepareParams, DeployHandlerLogger.fromPrepareParams(prepareParams));
    }

    private PrepareAndActivateResult prepareAndActivate(File applicationDir, PrepareParams prepareParams, DeployHandlerLogger logger) {
        long sessionId = createSession(prepareParams.getApplicationId(),
                                       prepareParams.getTimeoutBudget(),
                                       applicationDir,
                                       logger);
        Deployment deployment = prepare(sessionId, prepareParams, logger);

        RuntimeException activationFailure = null;
        if ( ! prepareParams.isDryRun()) try {
            deployment.activate();
        }
        catch (ParentHostUnavailableException | ApplicationLockException e) {
            activationFailure = e;
        }
        return new PrepareAndActivateResult(new PrepareResult(sessionId, deployment.configChangeActions(), logger), activationFailure);
    }

    /**
     * Creates a new deployment from the active application, if available.
     * This is used for system internal redeployments, not on application package changes.
     *
     * @param application the active application to be redeployed
     * @return a new deployment from the local active, or empty if a local active application
     *         was not present for this id (meaning it either is not active or active on another
     *         node in the config server cluster)
     */
    @Override
    public Optional<com.yahoo.config.provision.Deployment> deployFromLocalActive(ApplicationId application) {
        return deployFromLocalActive(application, false);
    }

    /**
     * Creates a new deployment from the active application, if available.
     * This is used for system internal redeployments, not on application package changes.
     *
     * @param application the active application to be redeployed
     * @param bootstrap the deployment is done when bootstrapping
     * @return a new deployment from the local active, or empty if a local active application
     *         was not present for this id (meaning it either is not active or active on another
     *         node in the config server cluster)
     */
    @Override
    public Optional<com.yahoo.config.provision.Deployment> deployFromLocalActive(ApplicationId application,
                                                                                 boolean bootstrap) {
        return deployFromLocalActive(application,
                                     Duration.ofSeconds(configserverConfig.zookeeper().barrierTimeout()).plus(Duration.ofSeconds(5)),
                                     bootstrap);
    }

    /**
     * Creates a new deployment from the active application, if available.
     * This is used for system internal redeployments, not on application package changes.
     *
     * @param application the active application to be redeployed
     * @param timeout the timeout to use for each individual deployment operation
     * @param bootstrap the deployment is done when bootstrapping
     * @return a new deployment from the local active, or empty if a local active application
     *         was not present for this id (meaning it either is not active or active on another
     *         node in the config server cluster)
     */
    @Override
    public Optional<com.yahoo.config.provision.Deployment> deployFromLocalActive(ApplicationId application,
                                                                                 Duration timeout,
                                                                                 boolean bootstrap) {
        Optional<com.yahoo.config.provision.Deployment> infraDeployment = infraDeployer.flatMap(d -> d.getDeployment(application));
        if (infraDeployment.isPresent()) return infraDeployment;

        Tenant tenant = tenantRepository.getTenant(application.tenant());
        if (tenant == null) return Optional.empty();
        Optional<LocalSession> activeSession = getActiveLocalSession(tenant, application);
        if (activeSession.isEmpty()) return Optional.empty();
        TimeoutBudget timeoutBudget = new TimeoutBudget(clock, timeout);
        SessionRepository sessionRepository = tenant.getSessionRepository();
        DeployLogger logger = bootstrap ? new BaseDeployLogger() : new SilentDeployLogger();
        Session newSession = sessionRepository.createSessionFromExisting(activeSession.get(), true, timeoutBudget, logger);

        return Optional.of(Deployment.unprepared(newSession, this, hostProvisioner, deploymentConfigStore, logger, timeout, clock,
                                                 false /* don't validate as this is already deployed */, bootstrap));
    }

    @Override
    public Optional<Instant> activationTime(ApplicationId application) {
        Tenant tenant = tenantRepository.getTenant(application.tenant());
        if (tenant == null) return Optional.empty();

        Optional<Session> activeSession = getActiveSession(tenant, application);
        Optional<Instant> activatedTime = activeSession.map(Session::statusChanged);
        long sessionId = activeSession.map(Session::getSessionId).orElse(-1L);
        log.log(Level.FINE, application + " last activated " + activatedTime.orElse(Instant.EPOCH) + ", active session: " + sessionId);
        return activatedTime;
    }

    @Override
    public Optional<Instant> deployTime(ApplicationId application) {
        Tenant tenant = tenantRepository.getTenant(application.tenant());
        if (tenant == null) return Optional.empty();

        // TODO: Fallback to empty instead if no deploy time (in Vespa 9)
        Optional<Long> lastDeployedSession = tenant.getApplicationRepo().applicationData(application)
                .flatMap(ApplicationData::lastDeployedSession);
        if (lastDeployedSession.isEmpty()) return activationTime(application);

        Optional<Instant> createTime;
        try {
            createTime = Optional.of(getRemoteSession(tenant, lastDeployedSession.get()).getCreateTime());
        }
        catch (Exception e) {
            // Fallback to activation time, e.g. when last deployment failed before writing session data for new session
            createTime = activationTime(application);
        }
        log.log(Level.FINEST, application + " last deployed " + createTime);

        return createTime;
    }

    @Override
    public boolean readiedReindexingAfter(ApplicationId id, Instant instant) {
        Tenant tenant = tenantRepository.getTenant(id.tenant());
        if (tenant == null) return false;

        return tenant.getApplicationRepo().database().readReindexingStatus(id)
                     .flatMap(ApplicationReindexing::lastReadiedAt)
                     .map(readiedAt -> readiedAt.isAfter(instant))
                     .orElse(false);
    }

    public ApplicationId activate(Tenant tenant,
                                  long sessionId,
                                  TimeoutBudget timeoutBudget,
                                  boolean force) {
        DeployLogger logger = new SilentDeployLogger();
        Session session = getLocalSession(tenant, sessionId);
        Deployment deployment = Deployment.prepared(session, this, hostProvisioner, deploymentConfigStore, logger, timeoutBudget.timeout(), clock, false, force);
        deployment.activate();
        return sessionRepository(tenant).read(session).applicationId();
    }

    public Transaction deactivateCurrentActivateNew(Lock applicationLock, Optional<Session> active, Session prepared, boolean force) {
        Tenant tenant = tenantRepository.getTenant(prepared.getTenantName());
        Transaction transaction = tenant.getSessionRepository().createActivateTransaction(applicationLock, prepared);
        if (active.isPresent()) {
            checkIfActiveHasChanged(prepared, active.get(), force);
            checkIfActiveIsNewerThanSessionToBeActivated(prepared.getSessionId(), active.get().getSessionId());
            transaction.add(active.get().createDeactivateTransaction().operations());
        }
        transaction.add(updateMetaDataWithDeployTimestamp(tenant, clock.instant()));
        return transaction;
    }

    private List<Transaction.Operation> updateMetaDataWithDeployTimestamp(Tenant tenant, Instant deployTimestamp) {
        TenantMetaData tenantMetaData = getTenantMetaData(tenant).withLastDeployTimestamp(deployTimestamp);
        return tenantRepository.createWriteTenantMetaDataTransaction(tenantMetaData).operations();
    }

    TenantMetaData getTenantMetaData(Tenant tenant) {
        return tenantRepository.getTenantMetaData(tenant);
    }

    static void checkIfActiveHasChanged(Session session, Session activeSession, boolean ignoreStaleSessionFailure) {
        long activeSessionAtCreate = session.getActiveSessionAtCreate();
        log.log(Level.FINE, () -> activeSession.logPre() + "active session id at create time=" + activeSessionAtCreate);
        if (activeSessionAtCreate == 0) return; // No active session at create time, or session created for indeterminate app.

        long sessionId = session.getSessionId();
        long activeSessionSessionId = activeSession.getSessionId();
        log.log(Level.FINE, () -> activeSession.logPre() + "sessionId=" + sessionId +
                            ", current active session=" + activeSessionSessionId);
        if (activeSession.isNewerThan(activeSessionAtCreate) &&
            activeSessionSessionId != sessionId) {
            String errMsg = activeSession.logPre() + "This session " + sessionId +
                            " was prepared when session "+ activeSessionAtCreate + " was active," +
                            " but session " + activeSessionSessionId + " has since become active:";
            if (ignoreStaleSessionFailure) {
                log.warning(errMsg + " will activate anyway (by force)");
            } else {
                throw new ActivationConflictException(errMsg + " refusing to activate this session, please redeploy");
            }
        }
    }

    // Config generation is equal to session id, and config generation must be a monotonically increasing number
    static void checkIfActiveIsNewerThanSessionToBeActivated(long sessionId, long currentActiveSessionId) {
        if (sessionId < currentActiveSessionId) {
            throw new ActivationConflictException("Cannot activate session " + sessionId +
                                                  ", because it is older than current active session (" +
                                                  currentActiveSessionId + "), please try deploying again from start");
        }
    }

    private static SessionRepository sessionRepository(Tenant tenant) { return tenant.getSessionRepository(); }

    // ---------------- Application operations ----------------------------------------------------------------

    /**
     * Deletes an application and associated resources
     *
     * @return true if the application was found and deleted, false if it was not present
     * @throws RuntimeException if deleting the application fails. This method is exception safe.
     */
    public boolean delete(ApplicationId applicationId) {
        Tenant tenant = getTenant(applicationId);

        TenantApplications tenantApplications = tenant.getApplicationRepo();
        NestedTransaction transaction = new NestedTransaction();
        Optional<ApplicationTransaction> applicationTransaction = hostProvisioner.map(provisioner -> provisioner.lock(applicationId))
                                                                                 .map(lock -> new ApplicationTransaction(lock, transaction));
        try (var applicationLock = tenantApplications.lock(applicationId)) {
            Optional<Long> activeSession = tenantApplications.activeSessionOf(applicationId);
            CompletionWaiter waiter;
            if (activeSession.isPresent()) {
                try {
                    Session session = getRemoteSession(tenant, activeSession.get());
                    transaction.add(tenant.getSessionRepository().createSetStatusTransaction(session, Session.Status.DELETE));
                } catch (NotFoundException e) {
                    log.log(Level.INFO, TenantRepository.logPre(applicationId) + "Active session exists, but has not been deleted properly. Trying to cleanup");
                }
                waiter = tenantApplications.createRemoveApplicationWaiter(applicationId);
            } else {
                // If there's no active session, we still want to clean up any resources created in a failing prepare
                waiter = new NoopCompletionWaiter();
            }

            Curator curator = tenantRepository.getCurator();
            transaction.add(new ContainerEndpointsCache(tenant.getPath(), curator).delete(applicationId)); // TODO: Not unit tested
            // Delete any application roles
            transaction.add(new ApplicationRolesStore(curator, tenant.getPath()).delete(applicationId));
            // Delete endpoint certificates
            transaction.add(new EndpointCertificateMetadataStore(curator, tenant.getPath()).delete(applicationId));
            // This call will remove application in zookeeper. Watches in TenantApplications will remove the application
            // and allocated hosts in model and handlers in RPC server
            transaction.add(tenantApplications.createDeleteTransaction(applicationLock, applicationId));
            transaction.onCommitted(() -> log.log(Level.INFO, "Deleted " + applicationId));

            if (applicationTransaction.isPresent()) {
                hostProvisioner.get().remove(applicationTransaction.get());
                applicationTransaction.get().nested().commit();
            } else {
                transaction.commit();
            }

            // Wait for app being removed on other servers
            waiter.awaitCompletion(Duration.ofSeconds(30));

            return activeSession.isPresent();
        } finally {
            applicationTransaction.ifPresent(ApplicationTransaction::close);
        }
    }

    public HttpResponse proxyServiceHostnameRequest(ApplicationId applicationId, String hostName, String serviceName, HttpURL.Path path, Query query, HttpURL forwardedUrl) {
        return httpProxy.get(getApplication(applicationId), hostName, serviceName, path, query, forwardedUrl);
    }

    public Map<String, ClusterReindexing> getClusterReindexingStatus(ApplicationId applicationId) {
        return uncheck(() -> clusterReindexingStatusClient.getReindexingStatus(getApplication(applicationId)));
    }

    public Map<String, List<Token>> activeTokenFingerprints(ApplicationId applicationId) {
        return activeTokenFingerprints.get(getApplication(applicationId));
    }

    public Long getApplicationGeneration(ApplicationId applicationId) {
        return getApplication(applicationId).getApplicationGeneration();
    }

    public void restart(ApplicationId applicationId, HostFilter hostFilter) {
        hostProvisioner.ifPresent(provisioner -> provisioner.restart(applicationId, hostFilter));
    }

    public HttpResponse fileDistributionStatus(ApplicationId applicationId, Duration timeout) {
        return fileDistributionStatus.status(getApplication(applicationId), timeout);
    }

    public List<String> deleteUnusedFileDistributionReferences(FileDirectory fileDirectory) {
        Set<String> fileReferencesInUse = getFileReferencesInUse();
        log.log(Level.FINE, () -> "File references in use : " + fileReferencesInUse);

        List<String> toDelete = sortedUnusedFileReferences(fileDirectory.getRoot(), fileReferencesInUse);
        log.log(Level.FINE, () -> "File references not in use: " + toDelete);
        List<String> deleted = new ArrayList<>();
        toDelete.forEach(fileReference -> {
            try {
                // Note that a file reference will only be deleted if it is not in use and is old enough
                if (fileDirectory.delete(new FileReference(fileReference), this::isFileReferenceInUse, this::isFileReferenceOld))
                    deleted.add(fileReference);
            } catch (UncheckedIOException e) {
                log.log(Level.INFO, () -> "Deleting file reference not in use (" + fileReference + ") failed, probably deleted already: " + e.getMessage());
            }
        });
        log.log(Level.FINE, () -> "Deleted " + deleted.size() + " file references not in use");
        return deleted;
    }

    private boolean isFileReferenceOld(File file) {
        var keepFileReferencesDuration = Duration.ofMinutes(configserverConfig.keepUnusedFileReferencesMinutes());
        var instant = clock.instant().minus(keepFileReferencesDuration);
        return isLastModifiedBefore(file, instant);
    }

    private boolean isFileReferenceInUse(FileReference fileReference) {
        return getFileReferencesInUse().contains(fileReference.value());
    }

    private Set<String> getFileReferencesInUse() {
        Set<String> fileReferencesInUse = new HashSet<>();
        for (var applicationId : listApplications()) {
            Application app;
            try {
                 app = getApplication(applicationId);
            } catch (NotFoundException e) {
                continue; // Just skip if not found
            }
            fileReferencesInUse.addAll(app.getModel().fileReferences().stream()
                                          .map(FileReference::value)
                                          .collect(Collectors.toSet()));
        }
        return fileReferencesInUse;
    }

    private List<String> sortedUnusedFileReferences(File fileReferencesPath, Set<String> fileReferencesInUse) {
        Set<String> fileReferencesOnDisk = getFileReferencesOnDisk(fileReferencesPath);
        log.log(Level.FINEST, () -> "File references on disk (in " + fileReferencesPath + "): " + fileReferencesOnDisk);
        return fileReferencesOnDisk
                .stream()
                .filter(fileReference -> ! fileReferencesInUse.contains(fileReference))
                .sorted(Comparator.comparing(a -> {
                    try {
                        return lastModified(new File(fileReferencesPath, a));
                    } catch (UncheckedIOException e) {
                        log.log(Level.INFO, "Unable to get last modified time for file reference " + a + ", probably deleted");
                        return clock.instant();
                    }
                }))
                // Do max 20 at a time
                .limit(20)
                .toList();
    }

    public Set<FileReference> getFileReferences(ApplicationId applicationId) {
        return getOptionalApplication(applicationId).map(app -> app.getModel().fileReferences()).orElse(Set.of());
    }

    public ApplicationFile getApplicationFileFromSession(TenantName tenantName, long sessionId, HttpURL.Path path, Session.Mode mode) {
        Tenant tenant = tenantRepository.getTenant(tenantName);
        return getLocalSession(tenant, sessionId).getApplicationFile(Path.from(path.segments()), mode);
    }

    public Tenant getTenant(ApplicationId applicationId) {
        var tenant = tenantRepository.getTenant(applicationId.tenant());
        if (tenant == null) throw new NotFoundException("Tenant '" + applicationId.tenant() + "' not found");

        return tenant;
    }

    Application getApplication(ApplicationId applicationId) {
        return getApplication(applicationId, Optional.empty());
    }

    private Application getApplication(ApplicationId applicationId, Optional<Version> version) {
        Tenant tenant = getTenant(applicationId);
        Optional<ApplicationVersions> activeApplicationVersions = tenant.getSessionRepository().activeApplicationVersions(applicationId);
        if (activeApplicationVersions.isEmpty()) throw new NotFoundException("Unknown application id '" + applicationId + "'");

        return activeApplicationVersions.get().getForVersionOrLatest(version, clock.instant());
    }

    // Will return Optional.empty() if getting application fails (instead of throwing an exception)
    private Optional<Application> getOptionalApplication(ApplicationId applicationId) {
        try {
            return Optional.of(getApplication(applicationId));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public List<ApplicationId> listApplications() {
        return tenantRepository.getAllTenants().stream()
                .flatMap(tenant -> tenant.getApplicationRepo().activeApplications().stream())
                .toList();
    }

    private boolean isLastModifiedBefore(File fileReference, Instant instant) {
        return lastModified(fileReference).isBefore(instant);
    }

    private Instant lastModified(File fileReference) {
        BasicFileAttributes fileAttributes;
        try {
            fileAttributes = readAttributes(fileReference.toPath(), BasicFileAttributes.class);
            return fileAttributes.lastModifiedTime().toInstant();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Optional<String> getApplicationPackageReference(ApplicationId applicationId) {
        Optional<String> applicationPackage = Optional.empty();
        Optional<Session> session = getActiveSession(applicationId);
        if (session.isPresent()) {
            Optional<FileReference> applicationPackageReference = session.get().getApplicationPackageReference();
            File downloadDirectory = new File(Defaults.getDefaults().underVespaHome(configserverConfig().fileReferencesDir()));
            if (applicationPackageReference.isPresent() && ! fileReferenceExistsOnDisk(downloadDirectory, applicationPackageReference.get()))
                applicationPackage = Optional.of(applicationPackageReference.get().value());
        }
        return applicationPackage;
    }

    public List<Version> getAllVersions(ApplicationId applicationId) {
        return getActiveApplicationVersions(applicationId).map(ApplicationVersions::versions).orElse(List.of());
    }

    public HttpResponse validateSecretStore(ApplicationId applicationId, SystemName systemName, Slime slime) {
        Application application = getApplication(applicationId);
        return secretStoreValidator.validateSecretStore(application, systemName, slime);
    }

    public void removeStaleHostRegistryEntries() {
        Duration lockTimeout = Duration.ofSeconds(2);

        for (var tenant : tenantRepository.getAllTenants()) {
            TenantApplications tenantApplications = tenant.getApplicationRepo();
            SessionRepository sessionRepository = tenant.getSessionRepository();
            HostRegistry hostRegistry = tenantApplications.hostRegistry();

            // Phase A: Optimistic (lock-free) comparison of ApplicationId sets.
            // hostRegistry is global (hosts for all apps for all tenants), so scope to the current tenant.
            Set<ApplicationId> registryApps = hostRegistry.getApplicationIds().stream()
                    .filter(app -> app.tenant().equals(tenant.getName()))
                    .collect(Collectors.toSet());
            Set<ApplicationId> activeApps = Set.copyOf(tenantApplications.activeApplications());

            Set<ApplicationId> inRegistryOnly = new HashSet<>(registryApps);
            inRegistryOnly.removeAll(activeApps);

            Set<ApplicationId> inActiveOnly = new HashSet<>(activeApps);
            inActiveOnly.removeAll(registryApps);

            Set<ApplicationId> inBoth = new HashSet<>(registryApps);
            inBoth.retainAll(activeApps);

            // Phase B: Re-verify ApplicationId mismatches under lock
            for (ApplicationId app : inRegistryOnly) {
                try (var lock = tenantApplications.lock(app, lockTimeout)) {
                    if (hostRegistry.getHosts(app).isEmpty()) continue;
                    if (tenantApplications.activeApplications().contains(app)) continue;
                    log.log(INFO, "Host registry has hosts " + hostRegistry.getHosts(app) +
                            " for " + app + " but application is not active" +
                            " (tenant " + tenant.getName() + ")");
                } catch (UncheckedTimeoutException e) {
                    log.log(Level.FINE, "Could not acquire lock for " + app + ", skipping");
                } catch (RuntimeException e) {
                    log.log(Level.WARNING, "Error checking host registry for " + app + ": " +
                            Exceptions.toMessageString(e));
                }
            }

            for (ApplicationId app : inActiveOnly) {
                try (var lock = tenantApplications.lock(app, lockTimeout)) {
                    if (!tenantApplications.activeApplications().contains(app)) continue;
                    if (!hostRegistry.getHosts(app).isEmpty()) continue;
                    log.log(INFO, "Application " + app + " is active with hosts " +
                            getSessionHosts(app, tenantApplications, sessionRepository) +
                            " but has no hosts in host registry (tenant " + tenant.getName() + ")");
                } catch (UncheckedTimeoutException e) {
                    log.log(Level.FINE, "Could not acquire lock for " + app + ", skipping");
                } catch (RuntimeException e) {
                    log.log(Level.WARNING, "Error checking host registry for " + app + ": " +
                            Exceptions.toMessageString(e));
                }
            }

            // Phase C: Per-application host diff under lock
            for (ApplicationId app : inBoth) {
                try (var lock = tenantApplications.lock(app, lockTimeout)) {
                    Set<String> registryHosts = new HashSet<>(hostRegistry.getHosts(app));
                    Set<String> sessionHosts = getSessionHosts(app, tenantApplications, sessionRepository);

                    Set<String> inRegistryNotSession = new HashSet<>(registryHosts);
                    inRegistryNotSession.removeAll(sessionHosts);

                    Set<String> inSessionNotRegistry = new HashSet<>(sessionHosts);
                    inSessionNotRegistry.removeAll(registryHosts);

                    if (!inRegistryNotSession.isEmpty() || !inSessionNotRegistry.isEmpty()) {
                        log.log(INFO, "Host diff for " + app + " (tenant " + tenant.getName() + "): " +
                                "in registry but not session=" + inRegistryNotSession +
                                ", in session but not registry=" + inSessionNotRegistry);
                    }
                } catch (UncheckedTimeoutException e) {
                    log.log(Level.FINE, "Could not acquire lock for " + app + ", skipping");
                } catch (RuntimeException e) {
                    log.log(Level.WARNING, "Error checking host registry for " + app + ": " +
                            Exceptions.toMessageString(e));
                }
            }
        }
    }

    private static Set<String> getSessionHosts(ApplicationId app, TenantApplications tenantApplications, SessionRepository sessionRepository) {
        Set<String> sessionHosts = new HashSet<>();
        tenantApplications.activeSessionOf(app).ifPresent(sessionId -> {
            Session session = sessionRepository.getRemoteSession(sessionId);
            if (session != null) {
                session.getAllocatedHosts().getHosts()
                        .forEach(hostSpec -> sessionHosts.add(hostSpec.hostname()));
            }
        });
        return sessionHosts;
    }

    // ---------------- Convergence ----------------------------------------------------------------

    public ServiceResponse checkServiceForConfigConvergence(ApplicationId applicationId,
                                                            String hostAndPort,
                                                            Duration timeout,
                                                            Optional<Version> vespaVersion) {
        return convergeChecker.getServiceConfigGeneration(getApplication(applicationId, vespaVersion), hostAndPort, timeout);
    }

    public ServiceListResponse servicesToCheckForConfigConvergence(ApplicationId applicationId,
                                                                   Duration timeoutPerService,
                                                                   Optional<Version> vespaVersion) {
        return convergeChecker.checkConvergenceForAllServices(getApplication(applicationId, vespaVersion), timeoutPerService)
                              .withPendingRestarts(getPendingRestarts(applicationId));
    }

    public ConfigConvergenceChecker configConvergenceChecker() { return convergeChecker; }
    
    public ConfigStateChecker configStateChecker() { return configStateChecker; }

    public Availability verifyEndpoints(List<Endpoint> endpoints) {
        return endpointsChecker.endpointsAvailable(endpoints);
    }

    // ---------------- Logs ----------------------------------------------------------------

    public HttpResponse getLogs(ApplicationId applicationId, Optional<DomainName> hostname, Query apiParams) {
        Exception exception = null;
        HttpResponse unavailable = null;
        // Usually there is only one log server, but if we e.g. change ports or setup logserver in a different way between
        // model versions there could be multiple, try them in order until one works
        for (var uri : getLogServerUris(applicationId, hostname)) {
            try {
                HttpResponse response = logRetriever.getLogs(uri.withQuery(apiParams), activationTime(applicationId));
                // Log server host might be down or retired, try the next one if there is one
                if (response.getStatus() == SERVICE_UNAVAILABLE) {
                    unavailable = response;
                    continue;
                }
                return response;
            } catch (RuntimeException e) {
                exception = e;
                log.log(Level.INFO, e.getMessage());
            }
        }
        if (unavailable != null) return unavailable;
        if (exception == null) return HttpErrorResponse.notFoundError("No log server found for " + applicationId);
        return HttpErrorResponse.internalServerError(Exceptions.toMessageString(exception));
    }

    // ---------------- Methods to do call against tester containers in hosted ------------------------------

    public HttpResponse getTesterStatus(ApplicationId applicationId) {
        return testerClient.getStatus(getTesterHostname(applicationId), getTesterPort(applicationId));
    }

    public HttpResponse getTesterLog(ApplicationId applicationId, Long after) {
        return testerClient.getLog(getTesterHostname(applicationId), getTesterPort(applicationId), after);
    }

    public HttpResponse startTests(ApplicationId applicationId, String suite, byte[] config) {
        return testerClient.startTests(getTesterHostname(applicationId), getTesterPort(applicationId), suite, config);
    }

    public HttpResponse isTesterReady(ApplicationId applicationId) {
        return testerClient.isTesterReady(getTesterHostname(applicationId), getTesterPort(applicationId));
    }

    public HttpResponse getTestReport(ApplicationId applicationId) {
        return testerClient.getReport(getTesterHostname(applicationId), getTesterPort(applicationId));
    }

    private String getTesterHostname(ApplicationId applicationId) {
        return getTesterServiceInfo(applicationId).getHostName();
    }

    private int getTesterPort(ApplicationId applicationId) {
        ServiceInfo serviceInfo = getTesterServiceInfo(applicationId);
        return serviceInfo.getPorts().stream().filter(portInfo -> portInfo.getTags().contains("http")).findFirst().get().getPort();
    }

    private ServiceInfo getTesterServiceInfo(ApplicationId applicationId) {
        Application application = getApplication(applicationId);
        return application.getModel().getHosts().stream()
                .findFirst().orElseThrow(() -> new InternalServerException("Could not find any host for tester app " + applicationId.toFullString()))
                .getServices().stream()
                .filter(service -> CONTAINER.serviceName.equals(service.getServiceType()))
                .findFirst()
                .orElseThrow(() -> new InternalServerException("Could not find any tester container for tester app " + applicationId.toFullString()));
    }

    public static class TesterSuspendedException extends RuntimeException {
        public TesterSuspendedException(String message) {
            super(message);
        }
    }

    // ---------------- Session operations ----------------------------------------------------------------

    public Activation activate(Session session, ApplicationId applicationId, Collection<ClusterSpec> clusters,
                               boolean isBootstrap, boolean force) {
        NestedTransaction transaction = new NestedTransaction();
        Optional<ApplicationTransaction> applicationTransaction = hostProvisioner.map(provisioner -> provisioner.lock(applicationId))
                                                                                 .map(lock -> new ApplicationTransaction(lock, transaction));

        Tenant tenant = tenantRepository().getTenant(applicationId.tenant());
        try (var applicationLock = tenant.getApplicationRepo().lock(applicationId)) {
            Optional<Session> activeSession = getActiveSession(applicationId);
            var sessionZooKeeperClient = tenant.getSessionRepository().createSessionZooKeeperClient(session.getSessionId());
            CompletionWaiter waiter = sessionZooKeeperClient.createActiveWaiter();

            transaction.add(deactivateCurrentActivateNew(applicationLock, activeSession, session, force));
            if (applicationTransaction.isPresent()) {
                var hostsByCluster = session.getAllocatedHosts().getHostsByCluster();
                validate(hostsByCluster, clusters);
                var clusterHosts = clusters.stream().map(cluster -> new ClusterHosts(cluster, hostsByCluster.get(cluster.id()))).toList();
                hostProvisioner.get().activate(clusterHosts,
                                               new ActivationContext(session.getSessionId(), isBootstrap),
                                               applicationTransaction.get());
                applicationTransaction.get().nested().commit();
            } else {
                transaction.commit();
            }
            return new Activation(waiter, activeSession);
        } finally {
            applicationTransaction.ifPresent(ApplicationTransaction::close);
        }
    }

    private void validate(Map<ClusterSpec.Id, List<HostSpec>> hostsByCluster, Collection<ClusterSpec> clusters) {
        Set<ClusterSpec.Id> clusterIds = clusters.stream().map(ClusterSpec::id).collect(Collectors.toSet());
        if ( ! clusterIds.containsAll(hostsByCluster.keySet()))
            throw new IllegalArgumentException("Wanted to activate clusters " + clusters +
                                               ", but the list of hosts to activate has clusters " + hostsByCluster.keySet());
    }

    /**
     * Gets the active Session for the given application id.
     *
     * @return the active session, or null if there is no active session for the given application id.
     */
    public Optional<Session> getActiveSession(ApplicationId applicationId) {
        return getActiveSession(getTenant(applicationId), applicationId);
    }

    public long getSessionIdForApplication(ApplicationId applicationId) {
        Tenant tenant = getTenant(applicationId);
        if (! tenant.getApplicationRepo().exists(applicationId))
            throw new NotFoundException("Unknown application id '" + applicationId + "'");

        return requireActiveSession(tenant, applicationId).getSessionId();
    }

    public void validateThatSessionIsNotActive(Tenant tenant, long sessionId) {
        Session session = getRemoteSession(tenant, sessionId);
        if (Session.Status.ACTIVATE == session.getStatus())
            throw new IllegalArgumentException("Session is active: " + sessionId);
    }

    public void validateThatSessionIsPrepared(Tenant tenant, long sessionId) {
        Session session = getRemoteSession(tenant, sessionId);
        if ( Session.Status.PREPARE != session.getStatus())
            throw new IllegalArgumentException("Session not prepared: " + sessionId);
    }

    public long createSessionFromExisting(ApplicationId applicationId,
                                          boolean internalRedeploy,
                                          TimeoutBudget timeoutBudget,
                                          DeployLogger deployLogger) {
        Tenant tenant = getTenant(applicationId);
        SessionRepository sessionRepository = tenant.getSessionRepository();
        Session fromSession = requireActiveSession(tenant, applicationId);
        return sessionRepository.createSessionFromExisting(fromSession, internalRedeploy, timeoutBudget, deployLogger).getSessionId();
    }

    public long createSession(ApplicationId applicationId, TimeoutBudget timeoutBudget, InputStream in,
                              String contentType, DeployLogger logger) {
        File tempDir = uncheck(() -> Files.createTempDirectory("deploy")).toFile();
        long sessionId;
        try {
            sessionId = createSession(applicationId, timeoutBudget, decompressApplication(in, contentType, tempDir), logger);
        } finally {
            cleanupTempDirectory(tempDir, logger);
        }
        return sessionId;
    }

    public long createSession(ApplicationId applicationId, TimeoutBudget timeoutBudget, File applicationDirectory, DeployLogger deployLogger) {
        SessionRepository sessionRepository = getTenant(applicationId).getSessionRepository();
        Session session = sessionRepository.createSessionFromApplicationPackage(applicationDirectory, applicationId, timeoutBudget, deployLogger);
        return session.getSessionId();
    }

    public void deleteExpiredSessions(int maxSessionsToDelete) {
        tenantRepository.getAllTenants()
                .forEach(tenant -> tenant.getSessionRepository().deleteExpiredRemoteAndLocalSessions(session -> sessionIsActiveForItsApplication(tenant, session),
                                                                                                     maxSessionsToDelete));
    }

    private boolean sessionIsActiveForItsApplication(Tenant tenant, Session session) {
        Optional<ApplicationId> owner = session.getOptionalApplicationId();
        if (owner.isEmpty()) return true; // Chicken out ~(˘▾˘)~
        return tenant.getApplicationRepo().activeSessionOf(owner.get()).equals(Optional.of(session.getSessionId()));
    }

    // ---------------- Tenant operations ----------------------------------------------------------------


    public TenantRepository tenantRepository() {
        return tenantRepository;
    }

    // ---------------- SearchNode Metrics ------------------------------------------------------------------------

    public SearchNodeMetricsResponse getSearchNodeMetrics(ApplicationId applicationId) {
        Application application = getApplication(applicationId);
        SearchNodeMetricsRetriever searchNodeMetricsRetriever = new SearchNodeMetricsRetriever();
        return searchNodeMetricsRetriever.getMetrics(application);
    }

    // ---------------- Deployment Metrics V1 ------------------------------------------------------------------------

    public DeploymentMetricsResponse getDeploymentMetrics(ApplicationId applicationId) {
        Application application = getApplication(applicationId);
        return deploymentMetricsRetriever.getMetrics(application);
    }

    // ---------------- Misc operations ----------------------------------------------------------------

    public ApplicationMetaData getMetadataFromLocalSession(Tenant tenant, long sessionId) {
        return getLocalSession(tenant, sessionId).getMetaData();
    }

    private ApplicationCuratorDatabase requireDatabase(ApplicationId id) {
        return getTenant(id).getApplicationRepo().database();
    }

    public ApplicationReindexing getReindexing(ApplicationId id) {
        return requireDatabase(id).readReindexingStatus(id)
                                  .orElseThrow(() -> new NotFoundException("Reindexing status not found for " + id));
    }

    public void modifyReindexing(ApplicationId id, UnaryOperator<ApplicationReindexing> modifications) {
        getTenant(id).getApplicationRepo().database().modifyReindexing(id, ApplicationReindexing.empty(), modifications);
    }

    public PendingRestarts getPendingRestarts(ApplicationId id) {
        return requireDatabase(id).readPendingRestarts(id);
    }

    public void modifyPendingRestarts(ApplicationId id, UnaryOperator<PendingRestarts> modifications) {
        if (hostProvisioner.isEmpty()) return;
        getTenant(id).getApplicationRepo().database().modifyPendingRestarts(id, modifications);
    }

    public ConfigserverConfig configserverConfig() {
        return configserverConfig;
    }

    public ApplicationId getApplicationIdForHostname(String hostname) {
        Optional<ApplicationId> applicationId = tenantRepository.getAllTenantNames().stream()
                .map(tenantName -> tenantRepository.getTenant(tenantName).getApplicationRepo().resolveApplicationId(hostname))
                .filter(Objects::nonNull)
                .findFirst();
        return applicationId.orElse(null);
    }

    public FlagSource flagSource() { return flagSource; }

    private Session validateThatLocalSessionIsNotActive(Tenant tenant, long sessionId) {
        Session session = getLocalSession(tenant, sessionId);
        if (Session.Status.ACTIVATE.equals(session.getStatus())) {
            throw new IllegalArgumentException("Session " + sessionId + " for '" + tenant.getName() + "' is active");
        }
        return session;
    }

    private Session getLocalSession(Tenant tenant, long sessionId) {
        Session session = tenant.getSessionRepository().getLocalSession(sessionId);
        if (session == null) throw new NotFoundException("Local session " + sessionId + " for '" + tenant.getName() + "' was not found");

        return session;
    }

    private RemoteSession getRemoteSession(Tenant tenant, long sessionId) {
        RemoteSession session = tenant.getSessionRepository().getRemoteSession(sessionId);
        if (session == null) throw new NotFoundException("Remote session " + sessionId + " for '" + tenant.getName() + "' was not found");

        return session;
    }

    public Optional<ApplicationVersions> getActiveApplicationVersions(ApplicationId appId) {
        return getTenant(appId).getSessionRepository().activeApplicationVersions(appId);
    }

    private File decompressApplication(InputStream in, String contentType, File tempDir) {
        try (CompressedApplicationInputStream application =
                     CompressedApplicationInputStream.createFromCompressedStream(in, contentType, configserverConfig.maxApplicationPackageSize())) {
            return decompressApplication(application, tempDir);
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to decompress data in body", e);
        }
    }

    private File decompressApplication(CompressedApplicationInputStream in, File tempDir) {
        try {
            return in.decompress(tempDir);
        } catch (IOException | UncheckedIOException e) {
            throw new IllegalArgumentException("Unable to decompress application stream", e);
        }
    }

    private void cleanupTempDirectory(File tempDir, DeployLogger logger) {
        if (!IOUtils.recursiveDeleteDir(tempDir)) {
            logger.log(Level.WARNING, "Not able to delete tmp dir '" + tempDir + "'");
        }
    }

    private Session requireActiveSession(Tenant tenant, ApplicationId applicationId) {
        return getActiveSession(tenant, applicationId)
                .orElseThrow(() -> new IllegalArgumentException("Application '" + applicationId + "' has no active session."));
    }

    public Optional<Session> getActiveSession(Tenant tenant, ApplicationId applicationId) {
        TenantApplications applicationRepo = tenant.getApplicationRepo();
        return applicationRepo.activeSessionOf(applicationId).map(aLong -> tenant.getSessionRepository().getRemoteSession(aLong));
    }

    public Optional<LocalSession> getActiveLocalSession(Tenant tenant, ApplicationId applicationId) {
        TenantApplications applicationRepo = tenant.getApplicationRepo();
        return applicationRepo.activeSessionOf(applicationId).map(aLong -> tenant.getSessionRepository().getLocalSession(aLong));
    }

    public double getQuotaUsageRate(ApplicationId applicationId) {
        var application = getApplication(applicationId);
        return application.getModel().provisioned().clusters().values().stream()
                .map(cluster -> cluster.capacity().maxResources())// TODO: This may be unspecified -> 0
                .mapToDouble(resources -> resources.nodes() * resources.nodeResources().cost())
                .sum();
    }

    @Override
    public Duration serverDeployTimeout() { return Duration.ofSeconds(configserverConfig.zookeeper().barrierTimeout()); }

    List<HttpURL> getLogServerUris(ApplicationId applicationId, Optional<DomainName> hostname) {
        // Allow to get logs from a given hostname if the application is under the hosted-vespa tenant.
        // We make no validation that the hostname is actually allocated to the given application since
        // most applications under hosted-vespa are not known to the model, and it's OK for a user to get
        // logs for any host if they are authorized for the hosted-vespa tenant.
        if (hostname.isPresent() && HOSTED_VESPA_TENANT.equals(applicationId.tenant())) {
            int port = List.of("zone-config-servers", "controller").contains(applicationId.application().value()) ? 19071 : 8080;
            return List.of(HttpURL.create(Scheme.http, hostname.get(), port).withPath(HttpURL.Path.parse("logs")));
        }

        ApplicationVersions applicationVersions = getActiveApplicationVersions(applicationId)
                .orElseThrow(() -> new NotFoundException("Unable to get logs for " + applicationId + " (application not found)"));
        List<Pair<String, Integer>> hostInfo = logserverHostInfo(applicationVersions);
        return hostInfo.stream()
                .map(h -> HttpURL.create(Scheme.http, DomainName.of(h.getFirst()), h.getSecond(), HttpURL.Path.parse("logs")))
                .toList();
    }

    // Returns a list with hostname and port pairs for logserver container for all models/versions
    private List<Pair<String, Integer>> logserverHostInfo(ApplicationVersions applicationVersions) {
        return applicationVersions.applications().stream()
                .peek(app -> log.log(Level.FINE, "Finding logserver host and port for version " + app.getVespaVersion()))
                .map(Application::getModel)
                .flatMap(model -> model.getHosts().stream())
                .filter(hostInfo -> hostInfo.getServices().stream()
                        .anyMatch(serviceInfo -> serviceInfo.getServiceType().equalsIgnoreCase("logserver")))
                .map(hostInfo -> hostInfo.getServices().stream()
                        .filter(service -> LOGSERVER_CONTAINER.serviceName.equals(service.getServiceType()))
                        .findFirst()
                        .or(() -> hostInfo.getServices().stream()
                                .filter(service -> CONTAINER.serviceName.equals(service.getServiceType()))
                                .findFirst())
                        .orElseThrow(() -> new IllegalArgumentException("No container running on logserver host")))
                .map(s -> new Pair<>(s.getHostName(), servicePort(s)))
                .toList();
    }

    private int servicePort(ServiceInfo serviceInfo) {
        return serviceInfo.getPorts().stream()
                .filter(portInfo -> portInfo.getTags().stream().anyMatch(tag -> tag.equalsIgnoreCase("http")))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Could not find HTTP port"))
                .getPort();
    }

    public Zone zone() {
        return tenantRepository.zone();
    }

    public Clock clock() { return clock; }

    /**
     * Returns a timer for a deployment action. When closed, it emits the time in millis spent while holding it
     * as durationMetric if {@link ActionTimer#success()} was called, and increments failureMetric otherwise.
     * Deployment ID is used as dimensions.
     */
    public ActionTimer timerFor(ApplicationId id, String durationMetric, String failureMetric) {
        return new ActionTimer(metric, clock, id, configserverConfig.environment(), configserverConfig.region(),
                               durationMetric, failureMetric);
    }

    public static class ActionTimer implements AutoCloseable {

        private final Metric metric;
        private final Clock clock;
        private final Metric.Context context;
        private final String durationMetric;
        private final String failureMetric;
        private final Instant start;
        private boolean success = false;

        private ActionTimer(Metric metric, Clock clock, ApplicationId id, String environment, String region,
                            String durationMetric, String failureMetric) {
            this.metric = metric;
            this.clock = clock;
            this.context = metric.createContext(Map.of("applicationId", id.toFullString(),
                                                       "tenantName", id.tenant().value(),
                                                       "app", id.application().value() + "." + id.instance().value(),
                                                       "zone", environment + "." + region));
            this.durationMetric = durationMetric;
            this.failureMetric = failureMetric;
            this.start = clock.instant();
        }

        /** Marks the timed action as successful. Must be called before this is closed for the duration to be emitted. */
        public void success() { success = true; }

        @Override
        public void close() {
            if (success)
                metric.set(durationMetric, Duration.between(start, clock.instant()).toMillis(), context);
            else
                metric.add(failureMetric, 1, context);
        }

    }

    public static class Activation {

        private final CompletionWaiter waiter;
        private final OptionalLong sourceSessionId;

        public Activation(CompletionWaiter waiter, Optional<Session> sourceSession) {
            this.waiter = waiter;
            this.sourceSessionId = sourceSession.map(s -> OptionalLong.of(s.getSessionId())).orElse(OptionalLong.empty());
        }

        public void awaitCompletion(Duration timeout) {
            waiter.awaitCompletion(timeout);
        }

        /** The session ID this activation was based on, if any */
        public OptionalLong sourceSessionId() {
            return sourceSessionId;
        }

    }

    private static class NoopCompletionWaiter implements CompletionWaiter {

        @Override
        public void awaitCompletion(Duration timeout) {}

        @Override
        public void notifyCompletion() {}

    }

}
