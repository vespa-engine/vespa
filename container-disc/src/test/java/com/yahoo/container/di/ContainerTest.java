// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.container.di;

import com.google.inject.Guice;
import com.yahoo.component.AbstractComponent;
import com.yahoo.config.ConfigInstance;
import com.yahoo.config.di.IntConfig;
import com.yahoo.config.subscription.ConfigSource;
import com.yahoo.config.test.TestConfig;
import com.yahoo.container.core.config.BundleTestUtil;
import com.yahoo.container.core.config.TestBundle;
import com.yahoo.container.core.config.TestOsgi;
import com.yahoo.container.di.componentgraph.Provider;
import com.yahoo.container.di.componentgraph.core.ComponentGraph;
import com.yahoo.container.di.componentgraph.core.ComponentGraphTest.SimpleComponent;
import com.yahoo.container.di.componentgraph.core.ComponentNode.ComponentConstructorException;
import com.yahoo.container.di.config.Subscriber;
import com.yahoo.container.di.config.SubscriberFactory;
import com.yahoo.vespa.config.ConfigKey;
import com.yahoo.yolean.UncheckedInterruptedException;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.osgi.framework.Bundle;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * @author Tony Vaagenes
 * @author gjoranv
 * @author ollivir
 */
public class ContainerTest extends ContainerTestBase {

    @Test
    void components_can_be_created_from_config() {
        writeBootstrapConfigs();
        dirConfigSource.writeConfig("test", "stringVal \"myString\"");

        Container container = newContainer(dirConfigSource);

        ComponentTakingConfig component = createComponentTakingConfig(getNewComponentGraph(container));
        assertEquals("myString", component.config.stringVal());

        container.shutdownConfigRetriever();
    }

    @Test
    void components_are_reconfigured_after_config_update_without_bootstrap_configs() {
        writeBootstrapConfigs();
        dirConfigSource.writeConfig("test", "stringVal \"original\"");

        Container container = newContainer(dirConfigSource);
        ComponentGraph componentGraph = getNewComponentGraph(container);
        ComponentTakingConfig component = createComponentTakingConfig(componentGraph);

        assertEquals("original", component.config.stringVal());

        // Reconfigure
        dirConfigSource.writeConfig("test", "stringVal \"reconfigured\"");
        container.reloadConfig(2);

        ComponentGraph newComponentGraph = getNewComponentGraph(container, componentGraph);
        ComponentTakingConfig component2 = createComponentTakingConfig(newComponentGraph);
        assertEquals("reconfigured", component2.config.stringVal());

        container.shutdownConfigRetriever();
        container.shutdown(newComponentGraph);
    }

    @Test
    void graph_is_updated_after_bootstrap_update() {
        dirConfigSource.writeConfig("test", "stringVal \"original\"");
        writeBootstrapConfigs("id1");

        Container container = newContainer(dirConfigSource);

        ComponentGraph graph = getNewComponentGraph(container);
        ComponentTakingConfig component = createComponentTakingConfig(graph);
        assertEquals("id1", component.getId().toString());

        writeBootstrapConfigs(
                new ComponentEntry("id1", ComponentTakingConfig.class),
                new ComponentEntry("id2", ComponentTakingConfig.class));

        container.reloadConfig(2);
        ComponentGraph newGraph = getNewComponentGraph(container, graph);

        assertNotNull(ComponentGraph.getNode(newGraph, "id1"));
        assertNotNull(ComponentGraph.getNode(newGraph, "id2"));

        container.shutdownConfigRetriever();
        container.shutdown(newGraph);
    }

    @Test
    void bundle_from_previous_generation_is_uninstalled_when_not_used_in_the_new_generation() {
        ComponentEntry component1 = new ComponentEntry("component1", SimpleComponent.class);
        ComponentEntry component2 = new ComponentEntry("component2", SimpleComponent.class);

        writeBootstrapConfigsWithBundles(List.of("bundle-1"), List.of(component1));
        Container container = newContainer(dirConfigSource);
        ComponentGraph graph = getNewComponentGraph(container);

        // bundle-1 is installed
        assertEquals(1, osgi.getBundles().length);
        assertEquals("bundle-1", osgi.getBundles()[0].getSymbolicName());

        writeBootstrapConfigsWithBundles(List.of("bundle-2"), List.of(component2));
        container.reloadConfig(2);
        ComponentGraph newGraph = getNewComponentGraph(container, graph);

        // bundle-2 is installed, bundle-1 has been uninstalled
        assertEquals(1, osgi.getBundles().length);
        assertEquals("bundle-2", osgi.getBundles()[0].getSymbolicName());

        container.shutdownConfigRetriever();
        container.shutdown(newGraph);
    }

    @Test
    void component_is_deconstructed_when_not_reused() {
        writeBootstrapConfigs("id1", DestructableComponent.class);

        Container container = newContainer(dirConfigSource);

        ComponentGraph oldGraph = getNewComponentGraph(container);
        DestructableComponent componentToDestruct = oldGraph.getInstance(DestructableComponent.class);

        writeBootstrapConfigs("id2", DestructableComponent.class);
        container.reloadConfig(2);
        ComponentGraph newGraph = getNewComponentGraph(container, oldGraph);
        assertTrue(componentToDestruct.deconstructed);

        container.shutdownConfigRetriever();
        container.shutdown(newGraph);
    }

    @Disabled("because logAndDie is impossible(?) to verify programmatically")
    @Test
    void manually_verify_what_happens_when_first_graph_contains_component_that_throws_exception_in_ctor() {
        writeBootstrapConfigs("thrower", ComponentThrowingExceptionInConstructor.class);
        Container container = newContainer(dirConfigSource);
        try {
            getNewComponentGraph(container);
            fail("Expected to log and die.");
        } catch (Throwable t) {
            fail("Expected to log and die");
        }

        container.shutdownConfigRetriever();
    }

    /** Verifies that the active graph is retained when component construction fails, and that
     *  recovery succeeds on the next deployment. */
    @Test
    void previous_graph_is_retained_when_new_graph_contains_component_that_throws_exception_in_ctor() {
        ComponentEntry simpleComponentEntry = new ComponentEntry("simpleComponent", SimpleComponent.class);

        writeBootstrapConfigs(simpleComponentEntry);
        Container container = newContainer(dirConfigSource);
        ComponentGraph currentGraph = getNewComponentGraph(container);

        SimpleComponent simpleComponent = currentGraph.getInstance(SimpleComponent.class);

        writeBootstrapConfigs("thrower", ComponentThrowingExceptionInConstructor.class);
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, currentGraph, ComponentConstructorException.class);
        assertEquals(1, currentGraph.generation());

        // Also verify that next reconfig is successful
        ComponentEntry componentTakingConfigEntry = new ComponentEntry("componentTakingConfig", ComponentTakingConfig.class);
        dirConfigSource.writeConfig("test", "stringVal \"myString\"");
        writeBootstrapConfigs(simpleComponentEntry, componentTakingConfigEntry);
        container.reloadConfig(3);
        currentGraph = getNewComponentGraph(container, currentGraph);

        assertEquals(3, currentGraph.generation());
        assertSame(simpleComponent, currentGraph.getInstance(SimpleComponent.class));
        assertNotNull(currentGraph.getInstance(ComponentTakingConfig.class));

        container.shutdownConfigRetriever();
        container.shutdown(currentGraph);
    }

    @Test
    void bundle_from_generation_that_fails_in_component_construction_is_uninstalled() {
        ComponentEntry simpleComponentEntry = new ComponentEntry("simpleComponent", SimpleComponent.class);
        ComponentEntry throwingComponentEntry = new ComponentEntry("throwingComponent", ComponentThrowingExceptionInConstructor.class);

        writeBootstrapConfigsWithBundles(List.of("bundle-1"), List.of(simpleComponentEntry));
        Container container = newContainer(dirConfigSource);
        ComponentGraph currentGraph = getNewComponentGraph(container);

        // bundle-1 is installed
        assertEquals(1, osgi.getBundles().length);
        assertEquals("bundle-1", osgi.getBundles()[0].getSymbolicName());

        writeBootstrapConfigsWithBundles(List.of("bundle-2"), List.of(throwingComponentEntry));
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, currentGraph, ComponentConstructorException.class);
        assertEquals(1, currentGraph.generation());

        // bundle-1 is kept, bundle-2 has been uninstalled
        assertEquals(1, osgi.getBundles().length);
        assertEquals("bundle-1", osgi.getBundles()[0].getSymbolicName());

        container.shutdownConfigRetriever();
        container.shutdown(currentGraph);
    }

    /** Verifies that the active graph is retained when graph creation fails (component class
     *  cannot be resolved or its required config key is missing). */
    @Test
    void previous_graph_is_retained_when_new_graph_throws_exception_for_missing_config() {
        ComponentEntry simpleComponentEntry = new ComponentEntry("simpleComponent", SimpleComponent.class);

        writeBootstrapConfigs(simpleComponentEntry);
        Container container = newContainer(dirConfigSource);
        ComponentGraph currentGraph = getNewComponentGraph(container);

        currentGraph.getInstance(SimpleComponent.class);

        writeBootstrapConfigs("thrower", ComponentThrowingExceptionForMissingConfig.class);
        dirConfigSource.writeConfig("test", "stringVal \"myString\"");
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, currentGraph, ConfigFutureException.class);
        assertEquals(1, currentGraph.generation());

        container.shutdownConfigRetriever();
        container.shutdown(currentGraph);
    }

    @Test
    void bundle_from_generation_that_throws_in_graph_creation_phase_is_uninstalled() {
        ComponentEntry simpleComponent = new ComponentEntry("simpleComponent", SimpleComponent.class);
        ComponentEntry configThrower = new ComponentEntry("configThrower", ComponentThrowingExceptionForMissingConfig.class);

        writeBootstrapConfigsWithBundles(List.of("bundle-1"), List.of(simpleComponent));
        Container container = newContainer(dirConfigSource);
        ComponentGraph currentGraph = getNewComponentGraph(container);

        // bundle-1 is installed
        assertEquals(1, osgi.getBundles().length);
        assertEquals("bundle-1", osgi.getBundles()[0].getSymbolicName());

        writeBootstrapConfigsWithBundles(List.of("bundle-2"), List.of(configThrower));
        dirConfigSource.writeConfig("test", "stringVal \"myString\"");
        container.reloadConfig(2);

        assertNewComponentGraphFails(container, currentGraph, ConfigFutureException.class);
        assertEquals(1, currentGraph.generation());

        // bundle-1 is kept, bundle-2 has been uninstalled
        assertEquals(1, osgi.getBundles().length);
        assertEquals("bundle-1", osgi.getBundles()[0].getSymbolicName());

        container.shutdownConfigRetriever();
        container.shutdown(currentGraph);
    }

    /**
     * A transient failure to install a new application bundle (e.g. file distribution denying the download
     * because the config server has not yet registered file reference ownership) must not leave the container
     * stuck on the previous generation when a later generation delivers the same, unchanged bootstrap config.
     */
    @Test
    void bundle_install_is_retried_on_next_generation_after_transient_install_failure() throws Exception {
        // Install calls: gen 1 installs bundle-1, gen 2 fails installing bundle-2
        osgi = new TransientlyFailingOsgi(BundleTestUtil.testBundles(), 2);
        ComponentEntry simpleComponent = new ComponentEntry("simpleComponent", SimpleComponent.class);

        // Gen 1: bundle-1 — success
        writeBootstrapConfigsWithBundles(List.of("bundle-1"), List.of(simpleComponent));
        Container container = newContainer(dirConfigSource);
        ComponentGraph gen1Graph = getNewComponentGraph(container);
        assertEquals(1, gen1Graph.generation());

        // Gen 2: bundle-2 — install fails once, previous generation is retained
        writeBootstrapConfigsWithBundles(List.of("bundle-2"), List.of(simpleComponent));
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, gen1Graph, RuntimeException.class);
        assertEquals(1, gen1Graph.generation());
        assertEquals(List.of("bundle-1"), currentBundleNames());

        // Gen 3: same config as gen 2 (e.g. a system redeploy) — bundle-2 is now available and should be installed
        container.reloadConfig(3);

        ExecutorService exec = Executors.newFixedThreadPool(1);
        Future<ComponentGraph> future = exec.submit(() -> getNewComponentGraph(container, gen1Graph));
        try {
            ComponentGraph gen3Graph = future.get(3, TimeUnit.SECONDS);
            assertEquals(3, gen3Graph.generation());
            assertEquals(List.of("bundle-2"), currentBundleNames());
            container.shutdownConfigRetriever();
            container.shutdown(gen3Graph);
        } catch (TimeoutException e) {
            container.shutdownConfigRetriever();
            fail("Container got stuck after a transient bundle install failure: generation 3 has unchanged " +
                 "bootstrap config, so the failed bundle install is never retried");
        } finally {
            exec.shutdownNow();
        }
    }

    /**
     * Like the test above, but recovery starts while the failed generation is still the latest, and the next
     * generation, with unchanged config, arrives only after the replacement component subscriber has consumed
     * the failed generation. Then neither subscriber sees a config change, so the bootstrap configs must be retried.
     */
    @Test
    void bundle_install_is_retried_when_unchanged_generation_arrives_after_recovery_started() throws Exception {
        // Install calls: gen 1 installs bundle-1, gen 2 fails installing bundle-2
        osgi = new TransientlyFailingOsgi(BundleTestUtil.testBundles(), 2);
        var subscriberFactory = new ObservingSubscriberFactory(new CloudSubscriberFactory(dirConfigSource.configSource()), 2);
        ComponentEntry simpleComponent = new ComponentEntry("simpleComponent", SimpleComponent.class);

        // Gen 1: bundle-1: success
        writeBootstrapConfigsWithBundles(List.of("bundle-1"), List.of(simpleComponent));
        Container container = new Container(subscriberFactory, new com.yahoo.container.Container(),
                                            dirConfigSource.configId(), new TestDeconstructor(osgi), osgi);
        ComponentGraph gen1Graph = getNewComponentGraph(container);
        assertEquals(1, gen1Graph.generation());

        // Gen 2: bundle-2: install fails once, previous generation is retained
        writeBootstrapConfigsWithBundles(List.of("bundle-2"), List.of(simpleComponent));
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, gen1Graph, RuntimeException.class);
        assertEquals(List.of("bundle-1"), currentBundleNames());

        // Start recovery while gen 2 is the latest generation
        ExecutorService exec = Executors.newFixedThreadPool(1);
        Future<ComponentGraph> future = exec.submit(() -> getNewComponentGraph(container, gen1Graph));
        try {
            assertTrue(subscriberFactory.componentSubscriberGotGeneration.await(10, TimeUnit.SECONDS),
                       "Replacement component subscriber did not get generation 2");

            // Gen 3: same config as gen 2, published after the replacement component subscriber has consumed gen 2
            container.reloadConfig(3);
            ComponentGraph gen3Graph = future.get(10, TimeUnit.SECONDS);
            assertEquals(3, gen3Graph.generation());
            assertEquals(List.of("bundle-2"), currentBundleNames());
            container.shutdownConfigRetriever();
            container.shutdown(gen3Graph);
        } catch (TimeoutException e) {
            container.shutdownConfigRetriever();
            fail("Container got stuck after a transient bundle install failure: generation 3 has unchanged " +
                 "config, so the failed bundle install is never retried");
        } finally {
            exec.shutdownNow();
        }
    }

    /**
     * When a failed generation installed some of its new bundles before failing, those are uninstalled
     * asynchronously by the deconstructor. A retry that installs the same bundles must not get the same bundle
     * instances back and then have them uninstalled by the delayed cleanup of the failed generation.
     */
    @Test
    void retried_bundle_install_is_not_undone_by_delayed_cleanup_of_failed_generation() throws Exception {
        var availableBundles = Map.of("bundle-1", BundleTestUtil.BUNDLE_1,
                                      "bundle-2", BundleTestUtil.BUNDLE_2,
                                      "bundle-3", (Bundle) new TestBundle("bundle-3"));
        // Install calls: gen 1 installs bundle-1, gen 2 installs one of bundle-2/bundle-3 and fails on the other
        osgi = new TransientlyFailingOsgi(availableBundles, 3);
        var deconstructor = new GatedDeconstructor(osgi);
        ComponentEntry simpleComponent = new ComponentEntry("simpleComponent", SimpleComponent.class);

        // Gen 1: bundle-1: success
        writeBootstrapConfigsWithBundles(List.of("bundle-1"), List.of(simpleComponent));
        Container container = newContainer(dirConfigSource, deconstructor);
        ComponentGraph gen1Graph = getNewComponentGraph(container);
        assertEquals(1, gen1Graph.generation());

        // Gen 2: bundle-2 and bundle-3: one is installed, the other fails. Uninstall of the installed one is held back.
        writeBootstrapConfigsWithBundles(List.of("bundle-2", "bundle-3"), List.of(simpleComponent));
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, gen1Graph, RuntimeException.class);
        assertEquals(2, osgi.getInstalledBundles().size());

        // Gen 3: same config as gen 2: retry while the cleanup of gen 2 is still pending
        container.reloadConfig(3);
        ExecutorService exec = Executors.newFixedThreadPool(1);
        Future<ComponentGraph> future = exec.submit(() -> getNewComponentGraph(container, gen1Graph));
        try {
            // Release the cleanup once the retry has either completed or is waiting for the cleanup
            long deadline = System.currentTimeMillis() + 10_000;
            while ( ! future.isDone() && deconstructor.awaitCalled.getCount() > 0 && System.currentTimeMillis() < deadline)
                Thread.sleep(10);
            deconstructor.release();

            ComponentGraph gen3Graph = future.get(10, TimeUnit.SECONDS);
            assertEquals(3, gen3Graph.generation());
            assertTrue(deconstructor.awaitPendingDeconstructions(Duration.ofSeconds(10)));
            assertEquals(List.of("bundle-2", "bundle-3"), installedBundleNames(),
                         "Bundles of retried generation must still be installed after cleanup of failed generation");
            container.shutdownConfigRetriever();
            container.shutdown(gen3Graph);
        } finally {
            exec.shutdownNow();
            deconstructor.shutdown();
        }
    }

    /**
     * Waiting for cleanup of a failed generation must not delay shutdown, as that could exceed the shutdown deadline.
     */
    @Test
    void waiting_for_cleanup_of_failed_generation_is_cancelled_on_shutdown() throws Exception {
        var availableBundles = Map.of("bundle-1", BundleTestUtil.BUNDLE_1,
                                      "bundle-2", BundleTestUtil.BUNDLE_2,
                                      "bundle-3", (Bundle) new TestBundle("bundle-3"));
        osgi = new TransientlyFailingOsgi(availableBundles, 3);
        var deconstructor = new GatedDeconstructor(osgi);
        ComponentEntry simpleComponent = new ComponentEntry("simpleComponent", SimpleComponent.class);

        writeBootstrapConfigsWithBundles(List.of("bundle-1"), List.of(simpleComponent));
        Container container = newContainer(dirConfigSource, deconstructor);
        ComponentGraph gen1Graph = getNewComponentGraph(container);

        // Gen 2 fails, and the cleanup of its installed bundle is held back
        writeBootstrapConfigsWithBundles(List.of("bundle-2", "bundle-3"), List.of(simpleComponent));
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, gen1Graph, RuntimeException.class);

        container.reloadConfig(3);
        ExecutorService exec = Executors.newFixedThreadPool(1);
        Future<ComponentGraph> future = exec.submit(() -> getNewComponentGraph(container, gen1Graph));
        try {
            assertTrue(deconstructor.awaitCalled.await(10, TimeUnit.SECONDS), "Retry did not wait for cleanup");
            container.shutdownConfigRetriever();
            ExecutionException e = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof UncheckedInterruptedException, e.getCause().toString());
        } finally {
            deconstructor.release();
            exec.shutdownNow();
            deconstructor.shutdown();
        }
    }

    private List<String> currentBundleNames() {
        return osgi.getCurrentBundles().stream().map(Bundle::getSymbolicName).toList();
    }

    private List<String> installedBundleNames() {
        return osgi.getInstalledBundles().stream().map(Bundle::getSymbolicName).sorted().toList();
    }

    /**
     * Fails the n-th call to install, and, like Felix, returns the already installed bundle instance
     * when installing a bundle from a location that is already installed.
     */
    private static class TransientlyFailingOsgi extends TestOsgi {

        private final Map<String, Bundle> availableBundles;
        private final int failingInstallCall;
        private int installCalls = 0;

        TransientlyFailingOsgi(Map<String, Bundle> availableBundles, int failingInstallCall) {
            super(availableBundles);
            this.availableBundles = availableBundles;
            this.failingInstallCall = failingInstallCall;
        }

        @Override
        public synchronized List<Bundle> install(String fileReferenceValue) {
            if (++installCalls == failingInstallCall)
                throw new RuntimeException("File reference '" + fileReferenceValue + "' access denied");

            Bundle bundle = availableBundles.get(fileReferenceValue);
            if (getInstalledBundles().contains(bundle)) return List.of(bundle);
            return super.install(fileReferenceValue);
        }

        @Override
        public synchronized void removeBundle(Bundle bundle) {
            super.removeBundle(bundle);
        }
    }

    /** Counts down a latch when a component subscriber gets the given config generation. */
    private static class ObservingSubscriberFactory implements SubscriberFactory {

        private final SubscriberFactory delegate;
        private final long generation;
        final CountDownLatch componentSubscriberGotGeneration = new CountDownLatch(1);

        ObservingSubscriberFactory(SubscriberFactory delegate, long generation) {
            this.delegate = delegate;
            this.generation = generation;
        }

        @Override
        public Subscriber getSubscriber(Set<? extends ConfigKey<?>> configKeys, String name) {
            Subscriber subscriber = delegate.getSubscriber(configKeys, name);
            if ( ! name.startsWith("component")) return subscriber;

            return new Subscriber() {
                @Override
                public long waitNextGeneration(boolean isInitializing) {
                    long nextGeneration = subscriber.waitNextGeneration(isInitializing);
                    if (nextGeneration == generation) componentSubscriberGotGeneration.countDown();
                    return nextGeneration;
                }
                @Override public long generation() { return subscriber.generation(); }
                @Override public boolean configChanged() { return subscriber.configChanged(); }
                @Override public Map<ConfigKey<ConfigInstance>, ConfigInstance> config() { return subscriber.config(); }
                @Override public void close() { subscriber.close(); }
                @Override public boolean applyOnRestart() { return subscriber.applyOnRestart(); }
            };
        }

        @Override
        public void reloadActiveSubscribers(long generation) { delegate.reloadActiveSubscribers(generation); }

        @Override
        public void close() { delegate.close(); }
    }

    /** Uninstalls bundles asynchronously, but not before {@link #release()} has been called. */
    private static class GatedDeconstructor implements ComponentDeconstructor {

        private final TestOsgi osgi;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch awaitCalled = new CountDownLatch(1);

        GatedDeconstructor(TestOsgi osgi) { this.osgi = osgi; }

        @Override
        public void deconstruct(long generation, List<Object> components, Collection<Bundle> bundles) {
            if (bundles.isEmpty()) return;
            var bundlesToRemove = List.copyOf(bundles);
            executor.execute(() -> {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                bundlesToRemove.forEach(osgi::removeBundle);
            });
        }

        @Override
        public boolean awaitPendingDeconstructions(Duration timeout) {
            awaitCalled.countDown();
            try {
                executor.submit(() -> { }).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                return true;
            } catch (TimeoutException e) {
                return false;
            } catch (InterruptedException e) {
                throw new UncheckedInterruptedException(e, true);
            } catch (ExecutionException e) {
                throw new RuntimeException(e);
            }
        }

        void release() { gate.countDown(); }

        @Override
        public void shutdown() { executor.shutdownNow(); }
    }

    private void assertNewComponentGraphFails(Container container, ComponentGraph currentGraph, Class<? extends RuntimeException> exception) {
        Container.ComponentGraphResult result = container.waitForNextGraphGeneration(currentGraph, Guice.createInjector(), true);
        result.oldComponentsCleanupTask().run();
        assertTrue(result.failed(), "Expected graph construction to fail");
        assertEquals(exception, result.failure().getClass());
        assertEquals(2, result.configGeneration());
    }

    @Test
    void getNewComponentGraph_hangs_waiting_for_valid_config_after_invalid_config() throws Exception {
        dirConfigSource.writeConfig("test", "stringVal \"original\"");
        writeBootstrapConfigs("myId", ComponentTakingConfig.class);

        Container container = newContainer(dirConfigSource);
        final ComponentGraph currentGraph = getNewComponentGraph(container);

        writeBootstrapConfigs("thrower", ComponentThrowingExceptionForMissingConfig.class);
        container.reloadConfig(2);

        assertThrows(ConfigFutureException.class,
                     () -> getNewComponentGraph(container, currentGraph));

        ExecutorService exec = Executors.newFixedThreadPool(1);
        dirConfigSource.clearCheckedConfigs();
        Future<ComponentGraph> newGraph = exec.submit(() -> getNewComponentGraph(container, currentGraph));
        dirConfigSource.awaitConfigChecked(10_000);
        try {
            newGraph.get(1500, TimeUnit.MILLISECONDS);
            fail("Expected waiting for new config.");
        } catch (TimeoutException ignored) {
            // expect to time out
        }

        dirConfigSource.clearCheckedConfigs();
        writeBootstrapConfigs("myId2", ComponentTakingConfig.class);
        container.reloadConfig(3);

        dirConfigSource.awaitConfigChecked(10_000);
        assertNotNull(newGraph.get(1000, TimeUnit.MILLISECONDS));

        container.shutdownConfigRetriever();
        container.shutdown(newGraph.get());
    }

    @Test
    void providers_are_destroyed() {
        writeBootstrapConfigs("id1", DestructableProvider.class);

        ComponentDeconstructor deconstructor = (generation, components, bundles) -> {
            components.forEach(component -> {
                if (component instanceof AbstractComponent) {
                    ((AbstractComponent) component).deconstruct();
                } else if (component instanceof Provider) {
                    ((Provider<?>) component).deconstruct();
                }
            });
            if (!bundles.isEmpty()) throw new IllegalArgumentException("This test should not use bundles");
        };

        Container container = newContainer(dirConfigSource, deconstructor);

        ComponentGraph oldGraph = getNewComponentGraph(container);
        DestructableEntity destructableEntity = oldGraph.getInstance(DestructableEntity.class);

        writeBootstrapConfigs("id2", DestructableProvider.class);
        container.reloadConfig(2);
        ComponentGraph graph = getNewComponentGraph(container, oldGraph);

        assertTrue(destructableEntity.deconstructed);

        container.shutdownConfigRetriever();
        container.shutdown(graph);
    }

    @Test
    void providers_are_invoked_only_when_needed() {
        writeBootstrapConfigs("id1", FailOnGetProvider.class);

        Container container = newContainer(dirConfigSource);

        ComponentGraph oldGraph = getNewComponentGraph(container);
        container.shutdown(oldGraph);
    }

    static class DestructableEntity {
        private boolean deconstructed = false;
    }

    public static class DestructableProvider implements Provider<DestructableEntity> {
        DestructableEntity instance = new DestructableEntity();

        public DestructableEntity get() {
            return instance;
        }

        public void deconstruct() {
            assertFalse(instance.deconstructed);
            instance.deconstructed = true;
        }
    }

    public static class FailOnGetProvider implements Provider<Integer> {

        public Integer get() {
            fail("Should never be called.");
            return null;
        }

        public void deconstruct() {
        }

    }

    public static class ComponentTakingConfig extends AbstractComponent {
        private final TestConfig config;

        public ComponentTakingConfig(TestConfig config) {
            assertNotNull(config);
            this.config = config;
        }
    }

    public static class ComponentThrowingExceptionInConstructor {
        public ComponentThrowingExceptionInConstructor() {
            throw new RuntimeException("This component fails upon construction.");
        }
    }

    public static class ComponentThrowingExceptionForMissingConfig extends AbstractComponent {
        public ComponentThrowingExceptionForMissingConfig(IntConfig intConfig) {
            fail("This component should never be created. Only used for tests where 'int' config is missing.");
        }
    }

    public static class ComponentThrowingOnConfigValue extends AbstractComponent {
        public ComponentThrowingOnConfigValue(TestConfig config) {
            if (config.stringVal().equals("throw"))
                throw new RuntimeException("Configured to throw");
        }
    }

    public static class DestructableComponent extends AbstractComponent {
        private boolean deconstructed = false;

        @Override
        public void deconstruct() {
            deconstructed = true;
        }
    }

    private ComponentTakingConfig createComponentTakingConfig(ComponentGraph componentGraph) {
        return componentGraph.getInstance(ComponentTakingConfig.class);
    }

    /**
     * Verifies that recovery after a construction failure does not subscribe to the old (active)
     * graph's config keys. If the failed generation introduces a component with no config, those
     * keys are empty in recovery, so subscribing to the previous component's now-removed config
     * key would cause a deadlock.
     */
    @Test
    void stale_config_keys_from_failed_construction_do_not_block_recovery() throws Exception {
        // Gen 1: ComponentTakingConfig (needs TestConfig) — succeeds
        writeBootstrapConfigs("componentTakingConfig", ComponentTakingConfig.class);
        dirConfigSource.writeConfig("test", "stringVal \"initial\"");

        var banningFactory = new BanningSubscriberFactory(dirConfigSource.configSource());
        Container container = new Container(
                banningFactory,
                new com.yahoo.container.Container(),
                dirConfigSource.configId(),
                new TestDeconstructor(osgi),
                osgi
        );

        ComponentGraph gen1Graph = getNewComponentGraph(container);
        assertEquals(1, gen1Graph.generation());
        assertNotNull(gen1Graph.getInstance(ComponentTakingConfig.class));

        // Gen 2: ComponentThrowingExceptionInConstructor — constructComponents fails, currentGraph stays at gen 1
        writeBootstrapConfigs("thrower", ComponentThrowingExceptionInConstructor.class);
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, gen1Graph, ComponentConstructorException.class);
        assertEquals(1, gen1Graph.generation());

        // Ban the TestConfig key — simulates config server no longer having this config
        banningFactory.banKeys(Set.of(new ConfigKey<>(TestConfig.class, dirConfigSource.configId())));

        // Gen 3: SimpleComponent (no config) — should recover if configKeys are correct
        writeBootstrapConfigs("simpleComponent", SimpleComponent.class);
        container.reloadConfig(3);

        ExecutorService exec = Executors.newFixedThreadPool(1);
        Future<ComponentGraph> future = exec.submit(() -> getNewComponentGraph(container, gen1Graph));
        try {
            ComponentGraph gen3Graph = future.get(3, TimeUnit.SECONDS);
            assertEquals(3, gen3Graph.generation());
            assertNotNull(gen3Graph.getInstance(SimpleComponent.class));
            container.shutdownConfigRetriever();
            container.shutdown(gen3Graph);
        } catch (ExecutionException e) {
            container.shutdownConfigRetriever();
            fail("Stale config keys from failed generation caused error: " + e.getCause().getMessage() +
                    ". The old graph's configKeys were used to subscribe after a failed constructComponents, " +
                    "but those keys no longer exist in the config server.");
        } catch (TimeoutException e) {
            container.shutdownConfigRetriever();
            fail("Container got stuck waiting for recovery — stale config keys may have caused a subscription " +
                    "deadlock");
        } finally {
            exec.shutdownNow();
        }
    }

    /**
     * Verifies that the container recovers when the same component is redeployed with a fixed
     * config value after a construction failure. Bootstrap config (ComponentsConfig) is unchanged
     * across all generations — only the component-specific config value changes. Without tracking
     * failedGraphConfigKeys, the container would get stuck waiting for a bootstrap generation
     * that never comes, because in recovery mode it would only watch bootstrap keys and miss
     * the component-config-only change.
     */
    @Test
    void reconfig_with_unchanged_bootstrap_works_after_failed_construction() throws Exception {
        // Gen 1: ComponentThrowingOnConfigValue with stringVal="ok" — success
        writeBootstrapConfigs("comp", ComponentThrowingOnConfigValue.class);
        dirConfigSource.writeConfig("test", "stringVal \"ok\"");
        Container container = newContainer(dirConfigSource);
        ComponentGraph gen1Graph = getNewComponentGraph(container);
        assertEquals(1, gen1Graph.generation());

        // Gen 2: same component, stringVal="throw" — construction fails, bootstrap UNCHANGED
        dirConfigSource.writeConfig("test", "stringVal \"throw\"");
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, gen1Graph, ComponentConstructorException.class);
        assertEquals(1, gen1Graph.generation());

        // Gen 3: same component, stringVal="ok" — should recover, bootstrap UNCHANGED
        dirConfigSource.writeConfig("test", "stringVal \"ok\"");
        container.reloadConfig(3);

        ExecutorService exec = Executors.newFixedThreadPool(1);
        Future<ComponentGraph> future = exec.submit(() -> getNewComponentGraph(container, gen1Graph));
        try {
            ComponentGraph gen3Graph = future.get(3, TimeUnit.SECONDS);
            assertEquals(3, gen3Graph.generation());
            assertNotNull(gen3Graph.getInstance(ComponentThrowingOnConfigValue.class));
            container.shutdownConfigRetriever();
            container.shutdown(gen3Graph);
        } catch (TimeoutException e) {
            container.shutdownConfigRetriever();
            fail("Container got stuck after failed construction with unchanged bootstrap config");
        } finally {
            exec.shutdownNow();
        }
    }

    /**
     * Verifies that a bootstrap change is correctly detected during recovery when the failed
     * generation had a component with config (failedGraphConfigKeys is non-empty). The fix
     * deployment replaces the component entirely, so the bootstrap subscriber must fire and
     * drive recovery rather than waiting for the old component's config key to change.
     */
    @Test
    void reconfig_with_bootstrap_change_works_after_failed_construction_with_config() throws Exception {
        // Gen 1: ComponentThrowingOnConfigValue with stringVal="ok" — success
        writeBootstrapConfigs("comp", ComponentThrowingOnConfigValue.class);
        dirConfigSource.writeConfig("test", "stringVal \"ok\"");
        Container container = newContainer(dirConfigSource);
        ComponentGraph gen1Graph = getNewComponentGraph(container);
        assertEquals(1, gen1Graph.generation());

        // Gen 2: same component, stringVal="throw" — construction fails, failedGraphConfigKeys = {TestConfig key}
        dirConfigSource.writeConfig("test", "stringVal \"throw\"");
        container.reloadConfig(2);
        assertNewComponentGraphFails(container, gen1Graph, ComponentConstructorException.class);
        assertEquals(1, gen1Graph.generation());

        // Gen 3: completely different component (bootstrap change: TestConfig no longer needed)
        writeBootstrapConfigs("simpleComponent", SimpleComponent.class);
        container.reloadConfig(3);

        ExecutorService exec = Executors.newFixedThreadPool(1);
        Future<ComponentGraph> future = exec.submit(() -> getNewComponentGraph(container, gen1Graph));
        try {
            ComponentGraph gen3Graph = future.get(3, TimeUnit.SECONDS);
            assertEquals(3, gen3Graph.generation());
            assertNotNull(gen3Graph.getInstance(SimpleComponent.class));
            container.shutdownConfigRetriever();
            container.shutdown(gen3Graph);
        } catch (TimeoutException e) {
            container.shutdownConfigRetriever();
            fail("Container got stuck after failed construction with config when bootstrap changed in recovery");
        } finally {
            exec.shutdownNow();
        }
    }

    /**
     * A SubscriberFactory that wraps CloudSubscriberFactory and can ban specific config keys.
     * After banKeys() is called, any newly-created Subscriber whose key set intersects the
     * banned set will throw IllegalArgumentException from waitNextGeneration(), simulating
     * the config server rejecting subscriptions to non-existent config keys.
     */
    private static class BanningSubscriberFactory implements SubscriberFactory {
        private final CloudSubscriberFactory delegate;
        private volatile Set<ConfigKey<?>> bannedKeys = Set.of();

        BanningSubscriberFactory(ConfigSource configSource) {
            this.delegate = new CloudSubscriberFactory(configSource);
        }

        void banKeys(Set<ConfigKey<?>> keys) {
            this.bannedKeys = Set.copyOf(keys);
        }

        @Override
        public Subscriber getSubscriber(Set<? extends ConfigKey<?>> configKeys, String name) {
            Subscriber sub = delegate.getSubscriber(configKeys, name);
            if (bannedKeys.isEmpty() || Collections.disjoint(configKeys, bannedKeys)) {
                return sub;
            }
            Set<ConfigKey<?>> offending = new HashSet<>(configKeys);
            offending.retainAll(bannedKeys);
            return new Subscriber() {
                @Override
                public long waitNextGeneration(boolean isInitializing) {
                    throw new IllegalArgumentException(
                            "Config server does not have keys: " + offending);
                }

                @Override
                public long generation() {
                    return sub.generation();
                }

                @Override
                public boolean configChanged() {
                    return sub.configChanged();
                }

                @Override
                public Map<ConfigKey<ConfigInstance>, ConfigInstance> config() {
                    return sub.config();
                }

                @Override
                public void close() {
                    sub.close();
                }

                @Override
                public boolean applyOnRestart() {
                    return sub.applyOnRestart();
                }
            };
        }

        @Override
        public void reloadActiveSubscribers(long generation) {
            delegate.reloadActiveSubscribers(generation);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    /**
     * Allows setting applyOnRestart for testing.
     */
    private static class TestSubscriberFactory extends CloudSubscriberFactory {
        private volatile boolean applyOnRestart = false;

        TestSubscriberFactory(ConfigSource configSource) {
            super(configSource);
        }

        void setApplyOnRestart(boolean applyOnRestart) {
            this.applyOnRestart = applyOnRestart;
        }

        @Override
        public Subscriber getSubscriber(
                Set<? extends ConfigKey<?>> configKeys, String name) {
            var delegate = super.getSubscriber(configKeys, name);
            return new Subscriber() {
                @Override
                public long waitNextGeneration(boolean isInitializing) {
                    return delegate.waitNextGeneration(isInitializing);
                }

                @Override
                public long generation() {
                    return delegate.generation();
                }

                @Override
                public boolean configChanged() {
                    return delegate.configChanged();
                }

                @Override
                public Map<ConfigKey<ConfigInstance>, ConfigInstance> config() {
                    return delegate.config();
                }

                @Override
                public void close() {
                    delegate.close();
                }

                @Override
                public boolean applyOnRestart() {
                    return applyOnRestart;
                }
            };
        }
    }

    @Test
    void applyOnRestart_updated_when_getting_new_component_graph() {
        writeBootstrapConfigs();
        dirConfigSource.writeConfig("test", "stringVal \"myString\"");

        var vespaContainer = new com.yahoo.container.Container();
        var testFactory = new TestSubscriberFactory(dirConfigSource.configSource());
        testFactory.setApplyOnRestart(true);

        var container = new Container(
                testFactory,
                vespaContainer,
                dirConfigSource.configId(),
                new TestDeconstructor(osgi),
                osgi);

        assertFalse(vespaContainer.applyOnRestart(),
                "applyOnRestart is initially false");

        var graph = getNewComponentGraph(container);

        assertTrue(vespaContainer.applyOnRestart(),
                  "Container should set applyOnRestart from config retriever");

        container.shutdownConfigRetriever();
        container.shutdown(graph);
    }
}
