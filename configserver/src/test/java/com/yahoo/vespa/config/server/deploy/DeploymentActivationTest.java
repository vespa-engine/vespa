// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.config.server.deploy;

import com.yahoo.config.provision.ActivationContext;
import com.yahoo.config.provision.ApplicationId;
import com.yahoo.config.provision.ApplicationLockException;
import com.yahoo.config.provision.ApplicationMutex;
import com.yahoo.config.provision.ApplicationTransaction;
import com.yahoo.config.provision.ClusterHosts;
import com.yahoo.config.provision.ParentHostUnavailableException;
import com.yahoo.config.provision.Zone;
import com.yahoo.config.model.provision.InMemoryProvisioner;
import com.yahoo.io.IOUtils;
import com.yahoo.path.Path;
import com.yahoo.vespa.config.server.MockProvisioner;
import com.yahoo.vespa.config.server.session.Session;
import com.yahoo.vespa.curator.CompletionTimeoutException;
import com.yahoo.vespa.curator.mock.MockCurator;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import static com.yahoo.vespa.config.server.deploy.DeployTester.createHostedModelFactory;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

public class DeploymentActivationTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final RecordingCurator curator = new RecordingCurator();

    @Test
    public void activation_without_waiting_uses_one_attempt_and_waits_for_completion() throws IOException {
        var provisioner = new RecordingProvisioner();
        var tester = deployApp(provisioner);
        var deployment = tester.redeployFromLocalActive().orElseThrow();

        long generation = deployment.activateWithoutWaitingForResources();

        assertEquals(generation, activeGeneration(tester));
        assertEquals(1, provisioner.activationAttempts);
        assertEquals(1, provisioner.committedActivations);
        assertEquals(1, curator.activationWaits);
        assertFalse(provisioner.provisioningLock.isLocked());

        assertEquals(generation, deployment.activateWithoutWaitingForResources());
        assertEquals(1, provisioner.activationAttempts);
        assertEquals(1, curator.activationWaits);

        tester.redeployFromLocalActive().orElseThrow().activate();
        assertEquals(3, provisioner.activationAttempts); // One readiness check and one activation.
        assertEquals(2, provisioner.committedActivations);
        assertEquals(2, curator.activationWaits);
        assertFalse(provisioner.provisioningLock.isLocked());
    }

    @Test
    public void unready_resources_do_not_commit_and_can_retry() throws IOException {
        var provisioner = new RecordingProvisioner();
        var tester = deployApp(provisioner);
        long generation = activeGeneration(tester);
        var deployment = tester.redeployFromLocalActive().orElseThrow();
        var failure = new ParentHostUnavailableException("Parent host is not ready");
        provisioner.activationFailure(failure);

        assertSame(failure, assertThrows(ParentHostUnavailableException.class,
                                         deployment::activateWithoutWaitingForResources));
        assertEquals(generation, activeGeneration(tester));
        assertEquals(Session.Status.PREPARE, ((Deployment) deployment).session().getStatus());
        assertEquals(1, provisioner.activationAttempts);
        assertEquals(0, provisioner.committedActivations);
        assertEquals(0, curator.activationWaits);
        assertFalse(provisioner.provisioningLock.isLocked());

        long activated = deployment.activateWithoutWaitingForResources();
        assertEquals(activated, activeGeneration(tester));
        assertEquals(2, provisioner.activationAttempts);
        assertEquals(1, provisioner.committedActivations);
        assertEquals(1, curator.activationWaits);
        assertFalse(provisioner.provisioningLock.isLocked());
    }

    @Test
    public void normal_bootstrap_checks_resources_before_committing() throws IOException {
        var provisioner = new RecordingProvisioner();
        var tester = deployApp(provisioner);
        var deployment = tester.applicationRepository().deployFromLocalActive(tester.applicationId(), true).orElseThrow();

        assertEquals(deployment.activate(), activeGeneration(tester));
        assertEquals(2, provisioner.activationAttempts);
        assertEquals(List.of(true, true), provisioner.bootstrapContexts);
        assertEquals(1, provisioner.committedActivations);
        assertEquals(1, curator.activationWaits);
        assertFalse(provisioner.provisioningLock.isLocked());
    }

    @Test
    public void lock_failure_does_not_commit_and_can_retry() throws IOException {
        var provisioner = new RecordingProvisioner();
        var tester = deployApp(provisioner);
        long generation = activeGeneration(tester);
        var deployment = tester.redeployFromLocalActive().orElseThrow();
        var failure = new ApplicationLockException("Application is locked");
        provisioner.lockFailure = failure;

        assertSame(failure, assertThrows(ApplicationLockException.class,
                                         deployment::activateWithoutWaitingForResources));
        assertEquals(generation, activeGeneration(tester));
        assertEquals(0, provisioner.activationAttempts);
        assertEquals(0, provisioner.committedActivations);
        assertFalse(provisioner.provisioningLock.isLocked());

        assertEquals(deployment.activateWithoutWaitingForResources(), activeGeneration(tester));
        assertEquals(1, provisioner.committedActivations);
        assertFalse(provisioner.provisioningLock.isLocked());
    }

    @Test
    public void activation_completion_failure_is_reported_after_commit() throws IOException {
        var provisioner = new RecordingProvisioner();
        var tester = deployApp(provisioner);
        var deployment = tester.redeployFromLocalActive().orElseThrow();
        var failure = new CompletionTimeoutException("Activation has not completed on other config servers");
        curator.activationFailure = failure;

        assertSame(failure, assertThrows(CompletionTimeoutException.class,
                                         deployment::activateWithoutWaitingForResources));
        assertEquals(((Deployment) deployment).session().getSessionId(), activeGeneration(tester));
        assertEquals(1, provisioner.activationAttempts);
        assertEquals(1, provisioner.committedActivations);
        assertEquals(1, curator.activationWaits);
        assertFalse(provisioner.provisioningLock.isLocked());
    }

    private DeployTester deployApp(RecordingProvisioner provisioner) throws IOException {
        provisioner.hostProvisioner(new InMemoryProvisioner(10, false));
        var tester = new DeployTester.Builder(temporaryFolder)
                .hostedConfigserverConfig(Zone.defaultZone())
                .modelFactory(createHostedModelFactory())
                .provisioner(provisioner)
                .curator(curator)
                .build();
        File application = temporaryFolder.newFolder();
        IOUtils.copyDirectory(new File("src/test/apps/hosted/"), application);
        var services = application.toPath().resolve("services.xml");
        Files.writeString(services, Files.readString(services).replace("<nodes count='1'/>", "<nodes count='2'/>"));
        tester.deployApp(application.getAbsolutePath());
        provisioner.activationAttempts = 0;
        provisioner.committedActivations = 0;
        provisioner.bootstrapContexts.clear();
        curator.activationWaits = 0;
        return tester;
    }

    private static long activeGeneration(DeployTester tester) {
        return tester.applicationRepository().getActiveSession(tester.applicationId()).orElseThrow().getSessionId();
    }

    private static class RecordingProvisioner extends MockProvisioner {
        final ReentrantLock provisioningLock = new ReentrantLock();
        final List<Boolean> bootstrapContexts = new ArrayList<>();
        int activationAttempts;
        int committedActivations;
        RuntimeException lockFailure;

        @Override
        public void activate(List<ClusterHosts> hosts, ActivationContext context, ApplicationTransaction transaction) {
            activationAttempts++;
            bootstrapContexts.add(context.isBootstrap());
            super.activate(hosts, context, transaction);
            transaction.nested().onCommitted(() -> committedActivations++);
        }

        @Override
        public ApplicationMutex lock(ApplicationId application) {
            if (lockFailure != null) {
                var failure = lockFailure;
                lockFailure = null;
                throw failure;
            }
            provisioningLock.lock();
            return new ApplicationMutex(application, provisioningLock::unlock);
        }
    }

    private static class RecordingCurator extends MockCurator {
        int activationWaits;
        RuntimeException activationFailure;

        @Override
        public CompletionWaiter createCompletionWaiter(Path path, String id, Duration waitForAll) {
            var delegate = super.createCompletionWaiter(path, id, waitForAll);
            if (!path.getName().equals("activeBarrier")) return delegate;
            return new CompletionWaiter() {
                @Override
                public void awaitCompletion(Duration timeout) {
                    activationWaits++;
                    if (activationFailure != null) throw activationFailure;
                    delegate.awaitCompletion(timeout);
                }

                @Override
                public void notifyCompletion() { delegate.notifyCompletion(); }
            };
        }
    }
}
