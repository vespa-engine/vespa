// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.container.di;

import com.google.inject.Injector;
import com.yahoo.config.ConfigInstance;
import com.yahoo.config.ConfigurationRuntimeException;
import com.yahoo.config.subscription.ConfigInterruptedException;
import com.yahoo.config.subscription.SubscriberClosedException;
import com.yahoo.container.ComponentsConfig;
import com.yahoo.container.bundle.BundleInstantiationSpecification;
import com.yahoo.container.di.ConfigRetriever.BootstrapConfigs;
import com.yahoo.container.di.ConfigRetriever.ComponentsConfigs;
import com.yahoo.container.di.ConfigRetriever.ConfigSnapshot;
import com.yahoo.container.di.componentgraph.core.ComponentGraph;
import com.yahoo.container.di.componentgraph.core.ComponentNode;
import com.yahoo.container.di.componentgraph.core.Node;
import com.yahoo.container.di.config.ApplicationBundlesConfig;
import com.yahoo.container.di.config.PlatformBundlesConfig;
import com.yahoo.container.di.config.SubscriberFactory;
import com.yahoo.text.Text;
import com.yahoo.vespa.config.ConfigKey;
import com.yahoo.yolean.UncheckedInterruptedException;
import org.osgi.framework.Bundle;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import static java.util.logging.Level.FINE;

/**
 * @author gjoranv
 * @author Tony Vaagenes
 * @author Olli Virtanen
 * @author glebashnik
 */
public class Container {

    private static final Logger log = Logger.getLogger(Container.class.getName());

    private final SubscriberFactory subscriberFactory;
    private final ConfigKey<ApplicationBundlesConfig> applicationBundlesConfigKey;
    private final ConfigKey<PlatformBundlesConfig> platformBundlesConfigKey;
    private final ConfigKey<ComponentsConfig> componentsConfigKey;
    private final ComponentDeconstructor destructor;
    private final Osgi osgi;

    private final ConfigRetriever retriever;
    private List<String> platformBundles;  // Used to verify that platform bundles don't change.
    private long previousConfigGeneration = -1L;
    private long leastGeneration = -1L;

    // Config keys from the most recently failed graph construction.
    // Set to the failed graph's keys when constructComponents fails (component class exists, keys are valid);
    // set to empty when graph creation itself fails (keys may be stale/missing after bootstrap change).
    // Used in recovery mode to subscribe to the right set of configs.
    private Set<ConfigKey<? extends ConfigInstance>> failedGraphConfigKeys = Set.of();

    // Set when graph creation fails (e.g. an application bundle could not be installed). The failed generation's
    // bootstrap configs have already been consumed by the bootstrap subscriber, so a later generation with
    // identical bootstrap configs would not be seen as changed. Retry with the bootstrap configs of the next
    // generation regardless, so that transient failures are recovered from without a restart.
    private boolean retryBootstrapConfigs = false;

    // Set when a failed generation installed new bundles, which are uninstalled asynchronously by the deconstructor.
    // Installing a bundle from the same location before that uninstall has run returns the same bundle instance,
    // which would then be uninstalled while in use, so pending deconstructions are awaited before installing bundles.
    private boolean awaitFailedGenerationCleanup = false;
    private static final Duration failedGenerationCleanupTimeout = Duration.ofMinutes(1);
    // Lets shutdown cancel the wait for failed generation cleanup, which could otherwise
    // make shutdown exceed its deadline (the reconfigurer thread is joined without being interrupted)
    private volatile boolean shuttingDown = false;
    private volatile Thread awaitingCleanupThread = null;

    public Container(SubscriberFactory subscriberFactory,
                     com.yahoo.container.Container vespaContainer,
                     String configId,
                     ComponentDeconstructor destructor,
                     Osgi osgi) {
        this.subscriberFactory = subscriberFactory;
        this.destructor = destructor;
        this.osgi = osgi;

        applicationBundlesConfigKey = new ConfigKey<>(ApplicationBundlesConfig.class, configId);
        platformBundlesConfigKey = new ConfigKey<>(PlatformBundlesConfig.class, configId);
        componentsConfigKey = new ConfigKey<>(ComponentsConfig.class, configId);
        var bootstrapKeys = Set.of(applicationBundlesConfigKey, platformBundlesConfigKey, componentsConfigKey);
        this.retriever = new ConfigRetriever(bootstrapKeys, subscriberFactory, vespaContainer);
    }

    public ComponentGraphResult waitForNextGraphGeneration(ComponentGraph oldGraph, Injector fallbackInjector, boolean isInitializing) {
        ComponentGraph newGraph;
        try {
            newGraph = waitForNewConfigGenAndCreateGraph(oldGraph, fallbackInjector, isInitializing);
            newGraph.reuseNodes(oldGraph);
        } catch (Throwable t) {
            Collection<Bundle> newBundlesFromFailedGen = osgi.completeBundleGeneration(Osgi.GenerationStatus.FAILURE);
            long bootstrapGeneration = getBootstrapGeneration();
            deconstructComponentsAndBundles(bootstrapGeneration, newBundlesFromFailedGen, List.of());
            if ( ! newBundlesFromFailedGen.isEmpty()) awaitFailedGenerationCleanup = true;
            // Graph creation failed: config keys may be stale (bootstrap changed, component class missing).
            // Use empty keys to force bootstrap-first retrieval on next attempt.
            failedGraphConfigKeys = Set.of();
            retryBootstrapConfigs = true;
            if (t instanceof SubscriberClosedException) {
                log.fine("Closing down waitForNextGraphGeneration()");
                throw t;
            }
            if (isSignal(t)) throw t;

            log.warning("Failed to set up component graph - uninstalling latest bundles. Bootstrap generation: " + bootstrapGeneration);
            invalidateGeneration(oldGraph.generation(), t);
            return ComponentGraphResult.failed(t, bootstrapGeneration);
        }

        try {
            constructComponents(newGraph);
        } catch (Throwable e) {
            Collection<Bundle> newBundlesFromFailedGen = osgi.completeBundleGeneration(Osgi.GenerationStatus.FAILURE);
            deconstructFailedGraph(oldGraph, newGraph, newBundlesFromFailedGen);
            if ( ! newBundlesFromFailedGen.isEmpty()) awaitFailedGenerationCleanup = true;
            // Construction failed: the component class exists, so its config keys are valid and can be
            // reused in recovery mode to detect config-only changes without needing a bootstrap reload.
            failedGraphConfigKeys = newGraph.configKeys();

            if (isSignal(e)) throw e;
            log.warning("Failed to construct components for generation '" + newGraph.generation() + "' - scheduling partial graph for deconstruction");
            invalidateGeneration(oldGraph.generation(), e);
            return ComponentGraphResult.failed(e, getBootstrapGeneration());
        }

        failedGraphConfigKeys = Set.of();
        Collection<Bundle> unusedBundlesFromPreviousGen = osgi.completeBundleGeneration(Osgi.GenerationStatus.SUCCESS);
        Runnable cleanupTask = createPreviousGraphDeconstructionTask(oldGraph, newGraph, unusedBundlesFromPreviousGen);
        return new ComponentGraphResult(newGraph, cleanupTask);
    }

    private static boolean isSignal(Throwable t) {
        return t instanceof UncheckedInterruptedException
            || t instanceof InterruptedException
            || t instanceof ConfigInterruptedException
            || t instanceof SubscriberClosedException;
    }

    private void constructComponents(ComponentGraph graph) {
        graph.nodes().forEach(n -> {
            if (Thread.interrupted())
                throw new UncheckedInterruptedException("Interrupted while constructing component graph", true);
            n.constructInstance();
        });
    }

    private ComponentGraph waitForNewConfigGenAndCreateGraph(
            ComponentGraph graph, Injector fallbackInjector, boolean isInitializing)
    {
        ConfigSnapshot snapshot;
        while (true) {
            // In recovery mode (leastGeneration > graph.generation()), use the config keys from the
            // most recently failed graph rather than the old graph's keys. If construction failed,
            // failedGraphConfigKeys has the failed graph's keys (valid: component class exists).
            // If graph creation failed, failedGraphConfigKeys is empty (forces bootstrap-first retrieval
            // to avoid subscribing to stale keys that no longer exist after a bootstrap change).
            var configKeys = leastGeneration > graph.generation()
                    ? failedGraphConfigKeys
                    : graph.configKeys();
            snapshot = retriever.getConfigs(configKeys, leastGeneration, isInitializing, retryBootstrapConfigs);
            if (snapshot instanceof BootstrapConfigs) retryBootstrapConfigs = false;

            if (log.isLoggable(FINE))
                log.log(FINE, Text.format("getConfigAndCreateGraph:\n" + "configKeys = %s\n" + "graph.generation = %s\n" + "snapshot = %s\n",
                                            configKeys, graph.generation(), snapshot));

            if (snapshot instanceof BootstrapConfigs) {
                if (getBootstrapGeneration() <= previousConfigGeneration) {
                    throw new IllegalStateException(Text.format(
                            "Got bootstrap configs out of sequence for old config generation %d.\n" + "Previous config generation is %d",
                            getBootstrapGeneration(), previousConfigGeneration));
                }
                log.log(FINE, () -> "Got new bootstrap generation\n" + configGenerationsString());

                if (graph.generation() == 0) {
                    platformBundles = getConfig(platformBundlesConfigKey, snapshot.configs()).bundlePaths();
                    osgi.installPlatformBundles(platformBundles);
                } else {
                    throwIfPlatformBundlesChanged(snapshot);
                }
                installApplicationBundles(snapshot.configs());

                graph = createComponentGraph(snapshot.configs(), getBootstrapGeneration(), fallbackInjector);

                // Continues loop

            } else if (snapshot instanceof ComponentsConfigs) {
                if (leastGeneration > graph.generation() && failedGraphConfigKeys.isEmpty()) {
                    // Recovery with empty config keys: snapshot contains only bootstrap configs.
                    // Rebuild graph to discover actual component config keys for next iteration.
                    throwIfPlatformBundlesChanged(snapshot);
                    installApplicationBundles(snapshot.configs());
                    retryBootstrapConfigs = false;
                    graph = createComponentGraph(snapshot.configs(), getComponentsGeneration(), fallbackInjector);
                    continue;
                }
                break;
            }
        }
        log.log(FINE, () -> "Got components configs,\n" + configGenerationsString());
        return createAndConfigureComponentGraph(snapshot.configs(), fallbackInjector);
    }

    private long getBootstrapGeneration() {
        return retriever.getBootstrapGeneration();
    }

    private long getComponentsGeneration() {
        return retriever.getComponentsGeneration();
    }

    private String configGenerationsString() {
        return Text.format("bootstrap generation = %d\n" + "components generation: %d\n" + "previous generation: %d",
                             getBootstrapGeneration(), getComponentsGeneration(), previousConfigGeneration);
    }

    private void throwIfPlatformBundlesChanged(ConfigSnapshot snapshot) {
        var checkPlatformBundles = getConfig(platformBundlesConfigKey, snapshot.configs()).bundlePaths();
        if (! checkPlatformBundles.equals(platformBundles))
            throw new RuntimeException("Platform bundles are not allowed to change!\nOld: " + platformBundles + "\nNew: " + checkPlatformBundles);
    }

    private ComponentGraph createAndConfigureComponentGraph(Map<ConfigKey<? extends ConfigInstance>, ConfigInstance> componentsConfigs,
                                                            Injector fallbackInjector) {
        ComponentGraph componentGraph = createComponentGraph(componentsConfigs, getComponentsGeneration(), fallbackInjector);
        componentGraph.setAvailableConfigs(componentsConfigs);
        return componentGraph;
    }

    private void deconstructFailedGraph(ComponentGraph currentGraph, ComponentGraph failedGraph, Collection<Bundle> bundlesFromFailedGraph) {
        Set<Object> currentComponents = Collections.newSetFromMap(new IdentityHashMap<>(currentGraph.size()));
        currentComponents.addAll(currentGraph.allConstructedComponentsAndProviders());

        List<Object> unusedComponents = new ArrayList<>();
        for (Object component : failedGraph.allConstructedComponentsAndProviders()) {
            if (!currentComponents.contains(component)) unusedComponents.add(component);
        }
        deconstructComponentsAndBundles(failedGraph.generation(), bundlesFromFailedGraph, unusedComponents);
    }

    private void deconstructComponentsAndBundles(long generation, Collection<Bundle> bundlesFromFailedGraph, List<Object> unusedComponents) {
        destructor.deconstruct(generation, unusedComponents, bundlesFromFailedGraph);
    }

    private Runnable createPreviousGraphDeconstructionTask(ComponentGraph oldGraph,
                                                           ComponentGraph newGraph,
                                                           Collection<Bundle> obsoleteBundles) {
        Map<Object, ?> newComponents = new IdentityHashMap<>(newGraph.size());
        for (Object component : newGraph.allConstructedComponentsAndProviders())
            newComponents.put(component, null);

        List<Object> obsoleteComponents = new ArrayList<>();
        for (Object component : oldGraph.allConstructedComponentsAndProviders())
            if ( ! newComponents.containsKey(component))
                obsoleteComponents.add(component);

        return () -> destructor.deconstruct(oldGraph.generation(), obsoleteComponents, obsoleteBundles);
    }

    private void installApplicationBundles(Map<ConfigKey<? extends ConfigInstance>, ConfigInstance> configsIncludingBootstrapConfigs) {
        if (awaitFailedGenerationCleanup) {
            awaitFailedGenerationCleanup();
            awaitFailedGenerationCleanup = false;
        }
        ApplicationBundlesConfig applicationBundlesConfig = getConfig(applicationBundlesConfigKey, configsIncludingBootstrapConfigs);
        osgi.useApplicationBundles(applicationBundlesConfig.bundles(), getBootstrapGeneration());
    }

    private void awaitFailedGenerationCleanup() {
        log.info("Waiting for bundles from failed generation to be uninstalled before installing bundles");
        awaitingCleanupThread = Thread.currentThread();
        try {
            if (shuttingDown)
                throw new UncheckedInterruptedException("Shutting down, not waiting for failed generation cleanup", false);
            if ( ! destructor.awaitPendingDeconstructions(failedGenerationCleanupTimeout))
                throw new IllegalStateException("Timed out after " + failedGenerationCleanupTimeout +
                                                " waiting for bundles from failed generation to be uninstalled");
        } finally {
            awaitingCleanupThread = null;
        }
    }

    private ComponentGraph createComponentGraph(Map<ConfigKey<? extends ConfigInstance>, ConfigInstance> configsIncludingBootstrapConfigs,
                                                long generation, Injector fallbackInjector) {
        previousConfigGeneration = generation;

        ComponentGraph graph = new ComponentGraph(generation);
        ComponentsConfig componentsConfig = getConfig(componentsConfigKey, configsIncludingBootstrapConfigs);
        if (componentsConfig == null) {
            throw new ConfigurationRuntimeException("The set of all configs does not include a valid 'components' config. Config set: "
                                                    + configsIncludingBootstrapConfigs.keySet());
        }
        addNodes(componentsConfig, graph);
        injectNodes(componentsConfig, graph);

        graph.complete(fallbackInjector);
        return graph;
    }

    private void addNodes(ComponentsConfig componentsConfig, ComponentGraph graph) {

        for (ComponentsConfig.Components config : componentsConfig.components()) {
            BundleInstantiationSpecification specification = bundleInstantiationSpecification(config);
            Class<?> componentClass = osgi.resolveClass(specification);
            Node componentNode = new ComponentNode(specification.id, config.configId(), componentClass, null);
            graph.add(componentNode);
        }
    }

    private void injectNodes(ComponentsConfig config, ComponentGraph graph) {
        for (ComponentsConfig.Components component : config.components()) {
            Node componentNode = ComponentGraph.getNode(graph, component.id());

            for (ComponentsConfig.Components.Inject inject : component.inject()) {
                //TODO: Support inject.name()
                componentNode.inject(ComponentGraph.getNode(graph, inject.id()));
            }
        }
    }

    private void invalidateGeneration(long generation, Throwable cause) {
        leastGeneration = Math.max(retriever.getComponentsGeneration(), retriever.getBootstrapGeneration()) + 1;
        if (!(cause instanceof InterruptedException) && !(cause instanceof ConfigInterruptedException) && !(cause instanceof SubscriberClosedException)) {
            log.log(Level.WARNING, newGraphErrorMessage(generation, cause), cause);
        }
    }

    private static String newGraphErrorMessage(long generation, Throwable cause) {
        String failedFirstMessage = "Failed to set up first component graph";
        String failedNewMessage = "Failed to set up new component graph";
        String constructMessage = " due to error when constructing one of the components";
        String retainMessage = ". Retaining previous component generation.";

        if (generation == 0) {
            if (cause instanceof ComponentNode.ComponentConstructorException) {
                return failedFirstMessage + constructMessage;
            } else {
                return failedFirstMessage;
            }
        } else {
            if (cause instanceof ComponentNode.ComponentConstructorException) {
                return failedNewMessage + constructMessage + retainMessage;
            } else {
                return failedNewMessage + retainMessage;
            }
        }
    }

    public void shutdown(ComponentGraph graph) {
        shutdownConfigRetriever();
        if (graph != null) {
            // As we are shutting down, there is no need to uninstall bundles.
            deconstructComponentsAndBundles(graph.generation(), List.of(), graph.allConstructedComponentsAndProviders());
            destructor.shutdown();
        }
    }

    public void shutdownConfigRetriever() {
        // Set the flag before reading the thread, while the waiter does the opposite, so that either
        // the waiter sees the flag or we see (and interrupt) the waiter
        shuttingDown = true;
        Thread awaitingCleanup = awaitingCleanupThread;
        if (awaitingCleanup != null) awaitingCleanup.interrupt();
        retriever.shutdown();
    }

    // Reload config manually, when subscribing to non-configserver sources
    public void reloadConfig(long generation) {
        subscriberFactory.reloadActiveSubscribers(generation);
    }

    public static <T extends ConfigInstance> T getConfig(ConfigKey<T> key,
                                                         Map<ConfigKey<? extends ConfigInstance>, ConfigInstance> configs) {
        ConfigInstance inst = configs.get(key);

        if (inst == null || key.getConfigClass() == null) {
            throw new RuntimeException("Missing config " + key);
        }

        return key.getConfigClass().cast(inst);
    }
    
    private static BundleInstantiationSpecification bundleInstantiationSpecification(ComponentsConfig.Components config) {
        return BundleInstantiationSpecification.fromStrings(config.id(), config.classId(), config.bundle());
    }

    public static class ComponentGraphResult {
        private final ComponentGraph newGraph;
        private final Runnable oldComponentsCleanupTask;
        private final Throwable failure;
        private final long configGeneration;

        public ComponentGraphResult(ComponentGraph newGraph, Runnable oldComponentsCleanupTask) {
            this.newGraph = newGraph;
            this.oldComponentsCleanupTask = oldComponentsCleanupTask;
            this.failure = null;
            this.configGeneration = newGraph.generation();
        }

        private ComponentGraphResult(Throwable failure, long configGeneration) {
            this.newGraph = null;
            this.oldComponentsCleanupTask = () -> {};
            this.failure = failure;
            this.configGeneration = configGeneration;
        }

        public static ComponentGraphResult failed(Throwable failure, long configGeneration) {
            return new ComponentGraphResult(failure, configGeneration);
        }

        public ComponentGraph newGraph() { return newGraph; }
        public Runnable oldComponentsCleanupTask() { return oldComponentsCleanupTask; }
        public boolean failed() { return failure != null; }
        public Throwable failure() { return failure; }
        public long configGeneration() { return configGeneration; }
    }

}
