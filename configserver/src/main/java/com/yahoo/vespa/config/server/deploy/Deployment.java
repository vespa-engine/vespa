// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.config.server.deploy;

import ai.vespa.metrics.ConfigServerMetrics;
import com.yahoo.config.FileReference;
import com.yahoo.config.application.api.DeployLogger;
import com.yahoo.config.application.api.DeploymentInstanceSpec;
import com.yahoo.config.application.api.DeploymentSpec;
import com.yahoo.config.provision.ActivationContext;
import com.yahoo.config.provision.ApplicationId;
import com.yahoo.config.provision.ApplicationLockException;
import com.yahoo.config.provision.ApplicationMutex;
import com.yahoo.config.provision.ApplicationTransaction;
import com.yahoo.config.provision.BackupConfig;
import com.yahoo.config.provision.BlockWindow;
import com.yahoo.config.provision.ClusterHosts;
import com.yahoo.config.provision.ClusterSpec;
import com.yahoo.config.provision.DeploymentConfigStore;
import com.yahoo.config.provision.Environment;
import com.yahoo.config.provision.HostFilter;
import com.yahoo.config.provision.HostSpec;
import com.yahoo.config.provision.Provisioner;
import com.yahoo.config.provision.RegionName;
import com.yahoo.config.provision.TransientException;
import com.yahoo.transaction.NestedTransaction;
import com.yahoo.vespa.config.server.ApplicationRepository;
import com.yahoo.vespa.config.server.ApplicationRepository.ActionTimer;
import com.yahoo.vespa.config.server.ApplicationRepository.Activation;
import com.yahoo.vespa.config.server.TimeoutBudget;
import com.yahoo.vespa.config.server.application.Application;
import com.yahoo.vespa.config.server.configchange.ConfigChangeActions;
import com.yahoo.vespa.config.server.configchange.RefeedActions;
import com.yahoo.vespa.config.server.configchange.ReindexActions;
import com.yahoo.vespa.config.server.configchange.RestartActions;
import com.yahoo.vespa.config.server.session.ActivationTriggers.DeferredReconfiguration;
import com.yahoo.vespa.config.server.session.ActivationTriggers.NodeRestart;
import com.yahoo.vespa.config.server.session.ActivationTriggers.Reindexing;
import com.yahoo.vespa.config.server.session.PrepareParams;
import com.yahoo.vespa.config.server.session.Session;
import com.yahoo.vespa.config.server.session.SessionRepository;
import com.yahoo.yolean.Exceptions;
import com.yahoo.yolean.concurrent.Memoized;
import com.yahoo.text.Text;
import com.yahoo.yolean.concurrent.Sleeper;

import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static com.yahoo.vespa.config.server.session.Session.Status.DELETE;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toSet;

/**
 * The process of deploying an application.
 * Deployments are created by an {@link ApplicationRepository}.
 * Instances of this are not multi-thread safe.
 *
 * @author Ulf Lilleengen
 * @author bratseth
 */
public class Deployment implements com.yahoo.config.provision.Deployment {

    private static final Logger log = Logger.getLogger(Deployment.class.getName());
    private static final Duration durationBetweenResourceReadyChecks = Duration.ofSeconds(60);

    /** The session containing the application instance to activate */
    private final Session session;
    private final ApplicationRepository applicationRepository;
    private final Supplier<PrepareParams> params;
    private final Optional<Provisioner> provisioner;
    private final Optional<DeploymentConfigStore> deploymentConfigStore;
    private final DeployLogger deployLogger;
    private final Clock clock;

    private boolean prepared;
    private ConfigChangeActions configChangeActions;

    private Deployment(Session session, ApplicationRepository applicationRepository, Supplier<PrepareParams> params,
                       Optional<Provisioner> provisioner, Optional<DeploymentConfigStore> deploymentConfigStore,
                       DeployLogger deployLogger, Clock clock, boolean prepared) {
        this.session = session;
        this.applicationRepository = applicationRepository;
        this.params = params;
        this.provisioner = provisioner;
        this.deploymentConfigStore = deploymentConfigStore;
        this.deployLogger = deployLogger;
        this.clock = clock;
        this.prepared = prepared;
    }

    public static Deployment unprepared(Session session, ApplicationRepository applicationRepository,
                                        Optional<Provisioner> provisioner, Optional<DeploymentConfigStore> deploymentConfigStore,
                                        PrepareParams params, DeployLogger logger, Clock clock) {
        return new Deployment(session, applicationRepository, () -> params, provisioner, deploymentConfigStore, logger, clock, false);
    }

    public static Deployment unprepared(Session session, ApplicationRepository applicationRepository,
                                        Optional<Provisioner> provisioner, Optional<DeploymentConfigStore> deploymentConfigStore,
                                        DeployLogger logger,
                                        Duration timeout, Clock clock, boolean validate, boolean isBootstrap) {
        Supplier<PrepareParams> params = createPrepareParams(clock, timeout, session, true, isBootstrap, !validate, false, true);
        return new Deployment(session, applicationRepository, params, provisioner, deploymentConfigStore, logger, clock, false);
    }

    public static Deployment prepared(Session session, ApplicationRepository applicationRepository,
                                      Optional<Provisioner> provisioner, Optional<DeploymentConfigStore> deploymentConfigStore,
                                      DeployLogger logger, Duration timeout, Clock clock, boolean isBootstrap, boolean force) {
        Supplier<PrepareParams> params = createPrepareParams(clock, timeout, session, false, isBootstrap, false, force, false);
        return new Deployment(session, applicationRepository, params, provisioner, deploymentConfigStore, logger, clock, true);
    }

    /** Prepares this. This does nothing if this is already prepared */
    @Override
    public void prepare() {
        if (prepared) return;

        try (ActionTimer timer = applicationRepository.timerFor(params.get().getApplicationId(),
                                                                ConfigServerMetrics.DEPLOYMENT_PREPARE_MILLIS.baseName(),
                                                                ConfigServerMetrics.DEPLOYMENT_PREPARE_FAILURES.baseName())) {
            configChangeActions = sessionRepository().prepareLocalSession(session, deployLogger, params.get(), clock.instant());
            prepared = true;
            logConfigChangeActions(configChangeActions(), deployLogger);
            timer.success();
        } catch (Exception e) {
            log.log(Level.FINE, "Preparing session " + session.getSessionId() + " failed, deleting it");
            deleteSession();
            throw e;
        }
    }

    /** Activates this. If it is not already prepared, prepare will be done first. */
    @Override
    public long activate() {
        return activate(true);
    }

    @Override
    public long activateWithoutWaitingForResources() {
        return activate(false);
    }

    private long activate(boolean waitForResources) {
        prepare();

        validateSessionStatus(session);
        if (sessionAlreadyActive(session))
            return configGeneration();

        Collection<ClusterSpec> clusters = getClustersFromModel();
        PrepareParams prepareParams = params.get();
        if (waitForResources)
            waitForResourcesOrTimeout(clusters, prepareParams, session, provisioner);

        var applicationId = session.getApplicationId();
        try (ActionTimer timer = applicationRepository.timerFor(applicationId,
                                                                ConfigServerMetrics.DEPLOYMENT_ACTIVATE_MILLIS.baseName(),
                                                                ConfigServerMetrics.DEPLOYMENT_ACTIVATE_FAILURES.baseName())) {
            var timeoutBudget = prepareParams.getTimeoutBudget().assertNotTimedOut(() -> "Timeout exceeded when trying to activate '" + applicationId + "'");

            applyDeferredReconfigurationOfClusters();
            var activation = applicationRepository.activate(session, applicationId, clusters, prepareParams.isBootstrap(), prepareParams.force());
            waitForActivation(applicationId, timeoutBudget, activation);
            restartServicesIfNeeded(applicationId);
            storeReindexing(applicationId);
            storeDeploymentConfig(applicationId);

            timer.success();
            return configGeneration();
        }
    }

    /** Returns the clusters built by this model, recorded during model building */
    private Collection<ClusterSpec> getClustersFromModel() {
        var applicationVersions = sessionRepository().ensureApplicationLoaded(sessionRepository().getRemoteSession(session.getSessionId()));
        return applicationVersions.provisioned().clusters().values();
    }

    private void waitForActivation(ApplicationId applicationId, TimeoutBudget timeoutBudget, Activation activation) {
        activation.awaitCompletion(timeoutBudget.timeLeft());
        Set<FileReference> fileReferences = applicationRepository.getFileReferences(applicationId);
        String fileReferencesText = fileReferences.size() > 10
                ? " " + fileReferences.size() + " file references"
                : "File references: " + fileReferences;
        log.log(Level.INFO, session.logPre() + "Session " + session.getSessionId() + " activated successfully using " +
                provisioner.map(provisioner -> provisioner.getClass().getSimpleName()).orElse("no host provisioner") +
                ". Config generation " + configGeneration() +
                activation.sourceSessionId().stream().mapToObj(id -> ". Based on session " + id).findFirst().orElse("") +
                ". " + fileReferencesText);
    }

    private Long configGeneration() {
        return session.getMetaData().getGeneration();
    }

    private void deleteSession() {
        sessionRepository().deleteLocalSession(session.getSessionId());
        try (var transaction = sessionRepository().createSetStatusTransaction(session, DELETE)) {
            transaction.commit();
        }
    }

    private SessionRepository sessionRepository() {
        return applicationRepository.tenantRepository().getTenant(params.get().getApplicationId().tenant()).getSessionRepository();
    }

    private void restartServicesIfNeeded(ApplicationId applicationId) {
        if (provisioner.isEmpty()) return;

        Set<String> nodesToRestart = session.getActivationTriggers().nodeRestarts().stream().map(NodeRestart::hostname).collect(toSet());
        if (nodesToRestart.isEmpty()) return;

        long configGeneration = session.getSessionId();
        applicationRepository.modifyPendingRestarts(applicationId, pendingRestarts -> pendingRestarts.withRestarts(configGeneration, nodesToRestart));
        String hostnames = nodesToRestart.stream().sorted().collect(joining(", "));
        deployLogger.log(Level.INFO, Text.format("Scheduled service restart of %d nodes: %s",
                                                   nodesToRestart.size(), hostnames));
        log.info(Text.format("%sWill schedule service restart of %d nodes after convergence on generation %d (unless restartOnDeploy enabled): %s",
                               session.logPre(), nodesToRestart.size(), configGeneration, hostnames));
        configChangeActions = configChangeActions == null ? null : configChangeActions.withRestartActions(new RestartActions());
    }

    private void storeReindexing(ApplicationId applicationId) {
        if ( ! applicationRepository.configserverConfig().hostedVespa()) return;

        List<Reindexing> entries = session.getActivationTriggers().reindexings();
        if (entries.isEmpty()) return;

        applicationRepository.modifyReindexing(applicationId, reindexing -> {
            for (Reindexing entry : entries)
                reindexing = reindexing.withPending(entry.clusterId(), entry.documentType(), session.getSessionId());

            return reindexing;
        });
        deployLogger.log(Level.INFO, Text.format("Scheduled reindexing of %d document types across %d clusters: %s",
                                                   entries.size(),
                                                   entries.stream().map(Reindexing::clusterId).distinct().count(),
                                                   entries.stream().collect(groupingBy(Reindexing::clusterId)).entrySet().stream()
                                                          .map(typesInCluster -> typesInCluster.getKey() + ": " +
                                                                                 typesInCluster.getValue().stream()
                                                                                               .map(Reindexing::documentType).collect(joining(", ")))
                                                          .collect(joining("; "))));
    }

    private void storeDeploymentConfig(ApplicationId applicationId) {
        if (deploymentConfigStore.isEmpty()) return;

        DeploymentSpec spec = session.getApplicationPackage().getDeploymentSpec();

        // Heap dump redaction applies in all environments, and falls back to the root level
        // when the instance is not declared in the spec (e.g. manually deployed environments).
        // The store must tolerate applications without an application record in the node repository,
        // e.g. infrastructure applications; this is called for every activation, including bootstrap.
        deploymentConfigStore.get().storeHeapDumpRedaction(applicationId, spec.heapDumpRedaction(applicationId.instance()));

        var telemetryExportConfig = session.telemetryExportConfig();

        // Backup and block windows apply only in production. Telemetry export applies in all environments,
        // also when the instance is not declared in the spec (e.g. manually deployed environments).
        if ( ! Environment.from(applicationRepository.configserverConfig().environment()).isProduction()) {
            deploymentConfigStore.get().store(applicationId, Optional.empty(), List.of(), telemetryExportConfig);
            return;
        }

        Optional<DeploymentInstanceSpec> instanceSpec = spec.instance(applicationId.instance());
        if (instanceSpec.isEmpty()) return;

        Optional<BackupConfig> backup = instanceSpec.get().backup()
                .map(b -> new BackupConfig(b.frequency(), BackupConfig.Granularity.valueOf(b.granularity().name())));

        Optional<RegionName> region = Optional.of(RegionName.from(applicationRepository.configserverConfig().region()));
        List<BlockWindow> blockWindows = instanceSpec.get().changeBlocker().stream()
                .filter(cb -> cb.appliesTo(region))
                .map(cb -> new BlockWindow(
                        cb.blocksRevisions(), cb.blocksVersions(), cb.blocksMaintenance(),
                        cb.window().days(),
                        cb.window().hours(),
                        cb.window().zone(),
                        cb.window().dateRange().start(),
                        cb.window().dateRange().end(),
                        cb.window().dateRange().startTime(),
                        cb.window().dateRange().endTime()))
                .toList();

        deploymentConfigStore.get().store(applicationId, backup, blockWindows, telemetryExportConfig);
    }

    private void applyDeferredReconfigurationOfClusters() {
        var clustersWithDeferredReconfiguration = session.getActivationTriggers().deferredReconfigurations().stream()
                .map(DeferredReconfiguration::clusterId)
                .collect(Collectors.toSet());
        if (clustersWithDeferredReconfiguration.isEmpty()) return;

        // Get the Vespa model of the session being activated and mark clusters for deferred reconfiguration
        var model = sessionRepository().getRemoteSession(session.getSessionId()).applicationVersions()
                .flatMap(versions -> versions.get(session.getVespaVersion()))
                .map(Application::getModel)
                .orElseThrow(() -> new IllegalStateException(
                        "Cannot apply deferred reconfiguration: no model available for session " + session.getSessionId()));
        model.markClustersForDeferredReconfiguration(clustersWithDeferredReconfiguration);
        clustersWithDeferredReconfiguration.forEach(clusterName ->
            deployLogger.log(Level.INFO, Text.format("Deferring reconfiguration of cluster '%s' until restart is completed", clusterName)));
    }

    /**
     * Request a restart of services of this application on hosts matching the filter.
     * This is sometimes needed after activation, but can also be requested without
     * doing prepare and activate in the same session.
     */
    @Override
    public void restart(HostFilter filter) {
        provisioner.get().restart(session.getApplicationId(), filter);
    }

    /** Exposes the session of this for testing only */
    public Session session() { return session; }

    /**
     * @return config change actions that need to be performed as result of prepare
     * @throws IllegalArgumentException if called without being prepared by this
     */
    public ConfigChangeActions configChangeActions() {
        if (configChangeActions != null) return configChangeActions;
        throw new IllegalArgumentException("No config change actions: " + (prepared ? "was already prepared" : "not yet prepared"));
    }

    private void validateSessionStatus(Session session) {
        long sessionId = session.getSessionId();
        if (Session.Status.NEW.equals(session.getStatus())) {
            throw new IllegalArgumentException(session.logPre() + "Session " + sessionId + " is not prepared");
        }
    }

    private boolean sessionAlreadyActive(Session session) {
        return Session.Status.ACTIVATE.equals(session.getStatus());
    }

    /**
     * @param clock system clock
     * @param timeout total timeout duration of prepare + activate
     * @param session the local session for this deployment
     * @param isBootstrap true if this deployment is done to bootstrap the config server
     * @param ignoreValidationErrors whether this model should be validated
     * @param force whether activation of this model should be forced
     */
    private static Supplier<PrepareParams> createPrepareParams(
            Clock clock, Duration timeout, Session session, boolean isInternalRedeployment,
            boolean isBootstrap, boolean ignoreValidationErrors, boolean force, boolean waitForResourcesInPrepare) {

        // Use supplier because we shouldn't/can't create this before validateSessionStatus() for prepared deployments,
        // memoize because we want to create this once for unprepared deployments
        return new Memoized<>(() -> {
            TimeoutBudget timeoutBudget = new TimeoutBudget(clock, timeout);

            PrepareParams.Builder params = new PrepareParams.Builder()
                    .applicationId(session.getApplicationId())
                    .vespaVersion(session.getVespaVersion().toString())
                    .vespaVersionToBuildFirst(session.getVersionToBuildFirst())
                    .timeoutBudget(timeoutBudget)
                    .ignoreValidationErrors(ignoreValidationErrors)
                    .isBootstrap(isBootstrap)
                    .isInternalRedeployment(isInternalRedeployment)
                    .force(force)
                    .waitForResourcesInPrepare(waitForResourcesInPrepare)
                    .tenantVaults(session.getTenantVaults())
                    .tenantSecretStores(session.getTenantSecretStores())
                    .dataplaneTokens(session.getDataplaneTokens())
                    .cloudResourceTags(session.getCloudResourceTags());
            session.getDockerImageRepository().ifPresent(params::dockerImageRepository);
            session.getAthenzDomain().ifPresent(params::athenzDomain);
            params.cloudAccount(session.getCloudAccount());

            return params.build();
        });
    }

    private void waitForResourcesOrTimeout(Collection<ClusterSpec> clusters,
                                           PrepareParams params,
                                           Session session,
                                           Optional<Provisioner> provisioner) {
        if (!params.waitForResourcesInPrepare() || provisioner.isEmpty()) return;

        Map<ClusterSpec.Id, List<HostSpec>> hostsByCluster = session.getAllocatedHosts().getHostsByCluster();
        ActivationContext context = new ActivationContext(session.getSessionId(), params.isBootstrap());
        AtomicReference<Exception> lastException = new AtomicReference<>();

        try (ActionTimer timer = applicationRepository.timerFor(session.getApplicationId(),
                                                                ConfigServerMetrics.DEPLOYMENT_WAIT_FOR_RESOURCES_MILLIS.baseName(),
                                                                ConfigServerMetrics.DEPLOYMENT_WAIT_FOR_RESOURCES_FAILURES.baseName())) {
            while (true) {
                params.getTimeoutBudget().assertNotTimedOut(
                        () -> "Timeout exceeded while waiting for application resources of '" + session.getApplicationId() + "'" +
                              Optional.ofNullable(lastException.get()).map(e -> ". Last exception: " + Exceptions.toMessageString(e)).orElse(""),
                        lastException.get());
                try (ApplicationMutex lock = provisioner.get().lock(session.getApplicationId())) {
                    // Call to activate to make sure that everything is ready, but do not commit the transaction
                    ApplicationTransaction transaction = new ApplicationTransaction(lock, new NestedTransaction());
                    var clusterHosts = clusters.stream().map(cluster -> new ClusterHosts(cluster, hostsByCluster.get(cluster.id()))).toList();
                    provisioner.get().activate(clusterHosts, context, transaction);
                    timer.success();
                    return;
                } catch (ApplicationLockException | TransientException e) {
                    lastException.set(e);
                    Sleeper.DEFAULT.sleep(durationBetweenResourceReadyChecks.toMillis());
                }
            }
        }
    }

    private void logConfigChangeActions(ConfigChangeActions actions, DeployLogger logger) {
        var isVespaCloud = applicationRepository.configserverConfig().hostedVespa();
        RestartActions restartActions = actions.getRestartActions();
        if ( ! restartActions.isEmpty()) {
            if (isVespaCloud)
                logger.log(Level.INFO, "Orchestrated service restart triggered due to change(s) from active to new application:\n" +
                        restartActions.format());
            else
                logger.log(Level.WARNING, "Change(s) between active and new application that require restart:\n" +
                        restartActions.format());
        }
        RefeedActions refeedActions = actions.getRefeedActions();
        if ( ! refeedActions.isEmpty()) {
            logger.logApplicationPackage(Level.WARNING,
                                         "Change(s) between active and new application that may require re-feed:\n" +
                                                 refeedActions.format());
        }
        ReindexActions reindexActions = actions.getReindexActions();
        if ( ! reindexActions.isEmpty()) {
            if (isVespaCloud)
                logger.log(Level.INFO, "Re-indexing triggered due to change(s) from active to new application:\n" +
                        reindexActions.format());
            else
                logger.log(Level.WARNING,
                           "Change(s) between active and new application that may require re-index:\n" +
                                   reindexActions.format());
        }
    }

}
