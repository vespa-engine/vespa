// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.config.server;

import ai.vespa.http.DomainName;
import ai.vespa.http.HttpURL.Query;
import com.yahoo.cloud.config.ConfigserverConfig;
import com.yahoo.component.Version;
import com.yahoo.config.ConfigInstance;
import com.yahoo.config.SimpletypesConfig;
import com.yahoo.config.application.api.ApplicationMetaData;
import com.yahoo.config.model.application.provider.BaseDeployLogger;
import com.yahoo.config.provision.AllocatedHosts;
import com.yahoo.config.provision.ApplicationId;
import com.yahoo.config.provision.ApplicationName;
import com.yahoo.config.provision.HostSpec;
import com.yahoo.config.provision.InstanceName;
import com.yahoo.config.provision.NetworkPorts;
import com.yahoo.config.provision.TenantName;
import com.yahoo.config.provision.exception.ActivationConflictException;
import com.yahoo.container.jdisc.HttpResponse;
import com.yahoo.io.IOUtils;
import com.yahoo.jdisc.Metric;
import com.yahoo.path.Path;
import com.yahoo.test.ManualClock;
import com.yahoo.text.Utf8;
import com.yahoo.vespa.config.ConfigKey;
import com.yahoo.vespa.config.ConfigPayload;
import com.yahoo.vespa.config.GetConfigRequest;
import com.yahoo.vespa.config.PayloadChecksum;
import com.yahoo.vespa.config.protocol.ConfigResponse;
import com.yahoo.vespa.config.protocol.DefContent;
import com.yahoo.vespa.config.protocol.VespaVersion;
import com.yahoo.vespa.config.server.application.ApplicationData;
import com.yahoo.vespa.config.server.application.TenantApplications;
import com.yahoo.vespa.config.server.deploy.TenantFileSystemDirs;
import com.yahoo.vespa.config.server.filedistribution.FileDirectory;
import com.yahoo.vespa.config.server.filedistribution.MockFileDistributionFactory;
import com.yahoo.vespa.config.server.http.v2.PrepareAndActivateResult;
import com.yahoo.vespa.config.server.http.v2.PrepareResult;
import com.yahoo.vespa.config.server.provision.HostProvisionerProvider;
import com.yahoo.vespa.config.server.session.PrepareParams;
import com.yahoo.vespa.config.server.session.Session;
import com.yahoo.vespa.config.server.session.SessionRepository;
import com.yahoo.vespa.config.server.tenant.Tenant;
import com.yahoo.vespa.config.server.tenant.TenantMetaData;
import com.yahoo.vespa.config.server.tenant.TenantRepository;
import com.yahoo.vespa.config.server.tenant.TestTenantRepository;
import com.yahoo.vespa.curator.Curator;
import com.yahoo.vespa.curator.mock.MockCurator;
import com.yahoo.vespa.flags.InMemoryFlagSource;
import com.yahoo.vespa.model.VespaModelFactory;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExpectedException;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static com.yahoo.vespa.config.server.session.Session.Status.ACTIVATE;
import static com.yahoo.vespa.config.server.session.Session.Status.DEACTIVATE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * @author hmusum
 */
public class ApplicationRepositoryTest {

    private final static File testApp = new File("src/test/apps/app");
    private final static File testAppJdiscOnly = new File("src/test/apps/app-jdisc-only");
    private final static File testAppJdiscOnlyRestart = new File("src/test/apps/app-jdisc-only-restart");
    private final static File testAppLogServerWithContainer = new File("src/test/apps/app-logserver-with-container");
    private final static File app1 = new File("src/test/apps/cs1");
    private final static File app2 = new File("src/test/apps/cs2");

    private final static TenantName tenant1 = TenantName.from("test1");
    private final static ManualClock clock = new ManualClock(Instant.now());

    private ApplicationRepository applicationRepository;
    private TenantRepository tenantRepository;
    private TimeoutBudget timeoutBudget;
    private Curator curator;
    private ConfigserverConfig configserverConfig;
    private FileDirectory fileDirectory;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @SuppressWarnings("deprecation")
    @Rule
    public ExpectedException exceptionRule = ExpectedException.none();

    @Before
    public void setup() throws IOException {
        curator = new MockCurator();
        configserverConfig = new ConfigserverConfig.Builder()
                .payloadCompressionType(ConfigserverConfig.PayloadCompressionType.Enum.UNCOMPRESSED)
                .configServerDBDir(temporaryFolder.newFolder().getAbsolutePath())
                .configDefinitionsDir(temporaryFolder.newFolder().getAbsolutePath())
                .fileReferencesDir(temporaryFolder.newFolder().getAbsolutePath())
                .keepUnusedFileReferencesMinutes(1)
                .build();
        InMemoryFlagSource flagSource = new InMemoryFlagSource();
        fileDirectory = new FileDirectory(configserverConfig);
        MockProvisioner provisioner = new MockProvisioner();
        tenantRepository = new TestTenantRepository.Builder()
                .withClock(clock)
                .withConfigserverConfig(configserverConfig)
                .withCurator(curator)
                .withFileDistributionFactory(new MockFileDistributionFactory(configserverConfig))
                .withFlagSource(flagSource)
                .withHostProvisionerProvider(HostProvisionerProvider.withProvisioner(provisioner, configserverConfig))
                .build();
        tenantRepository.addTenant(TenantRepository.HOSTED_VESPA_TENANT);
        tenantRepository.addTenant(tenant1);
        applicationRepository = new ApplicationRepository.Builder()
                .withTenantRepository(tenantRepository)
                .withConfigserverConfig(configserverConfig)
                .withLogRetriever(new MockLogRetriever())
                .withClock(clock)
                .withFlagSource(flagSource)
                .build();
        timeoutBudget = new TimeoutBudget(clock, Duration.ofSeconds(60));
    }

    @Test
    public void prepareAndActivateWithTenantMetaData() {
        long startTime = clock.instant().toEpochMilli();
        Duration duration = Duration.ofHours(1);
        clock.advance(duration);
        long deployTime = clock.instant().toEpochMilli();
        var result = prepareAndActivate(testApp);
        assertTrue(result.prepareResult().configChangeActions().getRefeedActions().isEmpty());
        assertTrue(result.prepareResult().configChangeActions().getReindexActions().isEmpty());
        assertTrue(result.prepareResult().configChangeActions().getRestartActions().isEmpty());

        applicationRepository.getActiveLocalSession(tenant(), applicationId()).get().getAllocatedHosts();

        assertEquals(startTime, tenantMetaData(tenant()).createdTimestamp().toEpochMilli());
        assertEquals(deployTime, tenantMetaData(tenant()).lastDeployTimestamp().toEpochMilli());

        // Creating a new tenant will have metadata with timestamp equal to current time
        clock.advance(duration);
        long createTenantTime = clock.instant().toEpochMilli();
        Tenant fooTenant = tenantRepository.addTenant(TenantName.from("foo"));
        assertEquals(createTenantTime, tenantMetaData(fooTenant).createdTimestamp().toEpochMilli());
        assertEquals(createTenantTime, tenantMetaData(fooTenant).lastDeployTimestamp().toEpochMilli());
    }

    @Test
    public void prepareAndActivateWithRestart() {
        applicationRepository = new ApplicationRepository.Builder()
                .withTenantRepository(tenantRepository)
                .withConfigserverConfig(configserverConfig)
                .withLogRetriever(new MockLogRetriever())
                .withClock(clock)
                .withConfigConvergenceChecker(new MockConfigConvergenceChecker(2))
                .build();

        prepareAndActivate(testAppJdiscOnly);
        var result = prepareAndActivate(testAppJdiscOnlyRestart);
        assertTrue(result.prepareResult().configChangeActions().getRefeedActions().isEmpty());
        assertFalse(result.prepareResult().configChangeActions().getRestartActions().isEmpty());
    }

    @Test
    public void prepareAndActivateWithRestartWithoutProvisioner() {
        applicationRepository = new ApplicationRepository.Builder()
                .withTenantRepository(tenantRepository)
                .build();

        prepareAndActivate(testAppJdiscOnly);
        var result = prepareAndActivate(testAppJdiscOnlyRestart);
        assertTrue(result.prepareResult().configChangeActions().getRefeedActions().isEmpty());
        assertFalse(result.prepareResult().configChangeActions().getRestartActions().isEmpty());
    }

    @Test
    public void createAndPrepareAndActivate() {
        var result = prepareAndActivateApp(testApp);
        assertTrue(result.prepareResult().configChangeActions().getRefeedActions().isEmpty());
        assertTrue(result.prepareResult().configChangeActions().getRestartActions().isEmpty());
    }

    @Test
    public void redeploy() {
        long firstSessionId = prepareAndActivateApp(testApp).prepareResult().sessionId();

        long secondSessionId = prepareAndActivateApp(testApp).prepareResult().sessionId();
        assertNotEquals(firstSessionId, secondSessionId);

        Session session = applicationRepository.getActiveLocalSession(tenant(), applicationId()).get();
        assertEquals(firstSessionId, session.getMetaData().getPreviousActiveGeneration());
    }

    @Test
    public void applicationData() {
        long firstSessionId = prepareAndActivateApp(testApp).prepareResult().sessionId();
        assertApplicationData(firstSessionId, firstSessionId);
        assertEquals(firstSessionId, applicationRepository.getActiveSession(applicationId()).get().getSessionId());

        // Create new session, no changes to application data
        long secondSessionId = createSession(applicationId(), timeoutBudget, testApp);
        assertNotEquals(firstSessionId, secondSessionId);
        assertApplicationData(firstSessionId, firstSessionId);

        // Prepare, last deployed session id should be the new one
        prepare(secondSessionId);
        assertApplicationData(firstSessionId, secondSessionId);

        // Activate, active session id should be the new one
        activate(applicationId(), secondSessionId, timeoutBudget);
        assertApplicationData(secondSessionId, secondSessionId);
    }

    @Test
    public void createFromActiveSession() {
        long originalSessionId = prepareAndActivateApp(testApp).prepareResult().sessionId();

        long sessionId = createSessionFromExisting(applicationId(), timeoutBudget);
        ApplicationMetaData originalApplicationMetaData = getApplicationMetaData(applicationId(), originalSessionId);
        ApplicationMetaData applicationMetaData = getApplicationMetaData(applicationId(), sessionId);

        assertNotEquals(sessionId, originalSessionId);
        assertEquals(originalApplicationMetaData.getApplicationId(), applicationMetaData.getApplicationId());
        assertEquals(originalApplicationMetaData.getGeneration().longValue(), applicationMetaData.getPreviousActiveGeneration());
        assertNotEquals(originalApplicationMetaData.getGeneration(), applicationMetaData.getGeneration());
    }


    @Test
    public void getLogs() throws IOException {
        prepareAndActivateApp(testAppLogServerWithContainer);
        assertCorrectLogserverUri(applicationId(), 19103);
        HttpResponse response = applicationRepository.getLogs(applicationId(), Optional.empty(), Query.empty());
        assertEquals(200, response.getStatus());
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        response.render(buffer);
        assertEquals("log line", buffer.toString(UTF_8));
    }

    @Test
    public void getLogsForConfigServer() {
        assertCorrectLogserverUri(ApplicationId.from("hosted-vespa", "zone-config-servers", "default"), 19071);
        assertCorrectLogserverUri(ApplicationId.from("hosted-vespa", "controller", "default"), 19071);
        assertCorrectLogserverUri(ApplicationId.from("hosted-vespa", "tenant-host", "default"), 8080);
    }

    private void assertCorrectLogserverUri(ApplicationId applicationId, int expectedPort) {
        var uris = applicationRepository.getLogServerUris(applicationId, Optional.of(DomainName.localhost));
        assertEquals(1, uris.size());
        assertEquals(URI.create("http://localhost:" + expectedPort + "/logs"), uris.get(0).asURI());
    }

    @Test
    public void deleteUnusedFileReferences() {
        File fileReferencesDir = new File(configserverConfig.fileReferencesDir());

        // Add file reference that is not in use and should be deleted (older than 'keepFileReferencesDuration')
        File filereferenceDirOldest = createFileReferenceOnDisk(new File(fileReferencesDir, "bar"));
        clock.advance(Duration.ofSeconds(1));

        // Add file references that are not in use should be deleted (baz0 and baz1)
        IntStream.range(0, 2).forEach(i -> {
            createFileReferenceOnDisk(new File(fileReferencesDir, "baz" + i));
            clock.advance(Duration.ofSeconds(1));
        });
        clock.advance(Duration.ofMinutes(configserverConfig.keepUnusedFileReferencesMinutes()));

        // Add file reference that is not in use, but should not be deleted (newer than 'keepFileReferencesDuration')
        File filereferenceDirNewest = createFileReferenceOnDisk(new File(fileReferencesDir, "foo"));

        applicationRepository = new ApplicationRepository.Builder()
                .withTenantRepository(tenantRepository)
                .withClock(clock)
                .withConfigserverConfig(configserverConfig)
                .build();

        // TODO: Deploy an app with a bundle or file that will be a file reference, too much missing in test setup to get this working now
        // PrepareParams prepareParams = new PrepareParams.Builder().applicationId(applicationId()).ignoreValidationErrors(true).build();
        // deployApp(new File("src/test/apps/app"), prepareParams);

        List<String> deleted = applicationRepository.deleteUnusedFileDistributionReferences(fileDirectory);
        List<String> expected = List.of("bar", "baz0", "baz1");
        assertEquals(expected.stream().sorted().toList(), deleted.stream().sorted().toList());
        // bar, baz0 and baz1 will be deleted and foo is not old enough to be considered
        assertFalse(filereferenceDirOldest.exists());
        assertFalse(new File(fileReferencesDir, "baz0").exists());
        assertFalse(new File(fileReferencesDir, "baz1").exists());
        assertTrue(filereferenceDirNewest.exists());
    }

    @Test
    public void deleteUnusedFileReferencesWithConcurrentlyDeletedFileReference() throws IOException {
        File fileReferencesDir = new File(configserverConfig.fileReferencesDir());

        // Create 20 old file references (more than the limit of 20 to be returned by sortedUnusedFileReferences)
        IntStream.range(0, 20).forEach(i -> {
            createFileReferenceOnDisk(new File(fileReferencesDir, "ref" + i));
            clock.advance(Duration.ofSeconds(1));
        });
        clock.advance(Duration.ofMinutes(configserverConfig.keepUnusedFileReferencesMinutes()));

        // Create a broken symlink to simulate a file reference that was concurrently deleted:
        // it appears in the directory listing but throws UncheckedIOException when lastModified is called.
        // With the fix (clock.instant()), this sorts as the newest entry and does not take a deletion slot.
        // Without the fix (Instant.EPOCH), it sorts first and displaces one old file reference.
        Files.createSymbolicLink(fileReferencesDir.toPath().resolve("concurrently-deleted"),
                                 java.nio.file.Path.of("/nonexistent/target"));

        applicationRepository = new ApplicationRepository.Builder()
                .withTenantRepository(tenantRepository)
                .withClock(clock)
                .withConfigserverConfig(configserverConfig)
                .build();

        List<String> deleted = applicationRepository.deleteUnusedFileDistributionReferences(fileDirectory);
        assertEquals(20, deleted.size());
        IntStream.range(0, 20).forEach(i -> assertFalse(new File(fileReferencesDir, "ref" + i).exists()));
    }

    private File createFileReferenceOnDisk(File filereference) {
        File fileReferenceDir = filereference.getParentFile();
        fileReferenceDir.mkdir();
        IOUtils.writeFile(filereference, Utf8.toBytes("test"));
        filereference.setLastModified(clock.instant().toEpochMilli());
        return filereference;
    }

    @Test
    public void delete() {
        SessionRepository sessionRepository = tenant().getSessionRepository();
        {
            var result = prepareAndActivateApp(testApp);
            long sessionId = result.prepareResult().sessionId();
            Session applicationData = sessionRepository.getLocalSession(sessionId);
            assertNotNull(applicationData);
            assertNotNull(applicationData.getApplicationId());
            assertNotNull(sessionRepository.getLocalSession(sessionId));
            assertNotNull(applicationRepository.getActiveSession(applicationId()));
            Path sessionNode = sessionRepository.getSessionPath(sessionId);
            assertTrue(curator.exists(sessionNode));
            TenantFileSystemDirs tenantFileSystemDirs = tenant().getApplicationRepo().getTenantFileSystemDirs();
            File sessionFile = new File(tenantFileSystemDirs.sessionsPath(), String.valueOf(sessionId));
            assertTrue(sessionFile.exists());

            // Delete app and verify that it has been deleted from repos and no application set exists
            assertTrue(applicationRepository.delete(applicationId()));
            assertTrue(applicationRepository.getActiveSession(applicationId()).isEmpty());
            assertEquals(Optional.empty(), sessionRepository.getRemoteSession(sessionId).applicationVersions());
            assertTrue(curator.exists(sessionNode));
            assertEquals(Session.Status.DELETE.name(), Utf8.toString(curator.getData(sessionNode.append("sessionState")).get()));
            assertTrue(sessionFile.exists());

            // Deleting a non-existent application will return false
            assertFalse(applicationRepository.delete(applicationId()));
        }

        {
            prepareAndActivateApp(testApp);
            assertTrue(applicationRepository.delete(applicationId()));
            prepareAndActivateApp(testApp);

            // Deploy another app (with id fooId)
            ApplicationId fooId = applicationId("fooId");
            PrepareParams prepareParams2 = new PrepareParams.Builder().applicationId(fooId).build();
            prepareAndActivateApp(testAppJdiscOnly, prepareParams2);
            assertNotNull(applicationRepository.getActiveSession(fooId));

            // Delete app with id fooId, should not affect original app
            assertTrue(applicationRepository.delete(fooId));
            assertNotNull(applicationRepository.getActiveSession(applicationId()));

            assertTrue(applicationRepository.delete(applicationId()));
        }
    }

    @Test
    public void internalRedeployDoesNotRecreateApplicationDeletedAfterItStarted() {
        prepareAndActivateApp(testApp);
        var deployment = applicationRepository.deployFromLocalActive(applicationId()).orElseThrow();
        assertTrue(applicationRepository.delete(applicationId()));

        var e = assertThrows(ActivationConflictException.class, deployment::prepare);
        assertTrue(e.getMessage(), e.getMessage().contains("application has no active session, it may have been deleted"));
        assertFalse(tenant().getApplicationRepo().exists(applicationId()));
    }

    @Test
    public void testMetrics() {
        MockMetric actual = new MockMetric();
        applicationRepository = new ApplicationRepository.Builder()
                .withTenantRepository(tenantRepository)
                .withMetric(actual)
                .withClock(new TickingClock())
                .build();
        prepareAndActivateApp(testAppLogServerWithContainer);

        assertEquals(Set.of("deployment.prepareMillis", "deployment.activateMillis"), actual.values.keySet());
        assertDurationRecorded(actual, "deployment.prepareMillis");
        assertDurationRecorded(actual, "deployment.activateMillis");
    }

    @Test
    public void testMetricsWhenPrepareFails() {
        MockMetric actual = new MockMetric();
        applicationRepository = new ApplicationRepository.Builder()
                .withTenantRepository(tenantRepository)
                .withMetric(actual)
                .withClock(new ManualClock())
                .build();
        assertThrows(IllegalArgumentException.class, () -> prepareAndActivateApp(new File("src/test/apps/illegalApp")));

        MockMetric expected = new MockMetric();
        expected.add("deployment.prepareFailures", 1, expected.createContext(metricContext()));
        assertEquals(expected.values, actual.values);
    }

    private static Map<String, ?> metricContext() {
        return Map.of("applicationId", "test1.testapp.default",
                      "tenantName", "test1",
                      "app", "testapp.default",
                      "zone", "prod.default");
    }

    private static void assertDurationRecorded(MockMetric metric, String name) {
        Map<Map<String, ?>, Number> values = metric.values.get(name);
        assertEquals(Set.of(metricContext()), values.keySet());
        assertTrue(name + " should be > 0", values.get(metricContext()).longValue() > 0);
    }

    /** A clock which advances one millisecond each time it is read. */
    private static class TickingClock extends ManualClock {

        @Override
        public Instant instant() {
            advance(Duration.ofMillis(1));
            return super.instant();
        }

    }

    @Test
    public void require_that_provision_info_can_be_read() {
        prepareAndActivate(testAppJdiscOnly);

        Tenant tenant = applicationRepository.getTenant(applicationId());
        Session session = applicationRepository.getActiveLocalSession(tenant, applicationId()).get();

        List<NetworkPorts.Allocation> list = new ArrayList<>();
        list.add(new NetworkPorts.Allocation(8080, "container", "container/container.0", "http"));
        list.add(new NetworkPorts.Allocation(19070, "configserver", "admin/configservers/configserver.0", "rpc"));
        list.add(new NetworkPorts.Allocation(19071, "configserver", "admin/configservers/configserver.0", "http"));
        list.add(new NetworkPorts.Allocation(19080, "logserver", "admin/logserver", "rpc"));
        list.add(new NetworkPorts.Allocation(19081, "logserver", "admin/logserver", "unused/1"));
        list.add(new NetworkPorts.Allocation(19082, "logserver", "admin/logserver", "unused/2"));
        list.add(new NetworkPorts.Allocation(19083, "logserver", "admin/logserver", "unused/3"));
        list.add(new NetworkPorts.Allocation(19089, "logd", "hosts/mytesthost2/logd", "http"));
        list.add(new NetworkPorts.Allocation(19090, "configproxy", "hosts/mytesthost2/configproxy", "rpc"));
        list.add(new NetworkPorts.Allocation(19092, "metricsproxy-container", "admin/metrics/mytesthost2", "http"));
        list.add(new NetworkPorts.Allocation(19093, "metricsproxy-container", "admin/metrics/mytesthost2", "http/1"));
        list.add(new NetworkPorts.Allocation(19094, "metricsproxy-container", "admin/metrics/mytesthost2", "rpc/admin"));
        list.add(new NetworkPorts.Allocation(19095, "metricsproxy-container", "admin/metrics/mytesthost2", "rpc/metrics"));
        list.add(new NetworkPorts.Allocation(19097, "config-sentinel", "hosts/mytesthost2/sentinel", "rpc"));
        list.add(new NetworkPorts.Allocation(19098, "config-sentinel", "hosts/mytesthost2/sentinel", "http"));
        list.add(new NetworkPorts.Allocation(19099, "slobrok", "admin/slobrok.0", "rpc"));
        list.add(new NetworkPorts.Allocation(19100, "container", "container/container.0", "http/1"));
        list.add(new NetworkPorts.Allocation(19101, "container", "container/container.0", "messaging"));
        list.add(new NetworkPorts.Allocation(19102, "container", "container/container.0", "rpc/admin"));
        list.add(new NetworkPorts.Allocation(19103, "logserver-container", "admin/logs/0", "http"));
        list.add(new NetworkPorts.Allocation(19104, "logserver-container", "admin/logs/0", "http/1"));
        list.add(new NetworkPorts.Allocation(19105, "logserver-container", "admin/logs/0", "rpc/admin"));
        list.add(new NetworkPorts.Allocation(19106, "slobrok", "admin/slobrok.0", "http"));

        AllocatedHosts info = session.getAllocatedHosts();
        assertNotNull(info);
        assertEquals(1, info.getHosts().size());
        assertTrue(info.getHosts().contains(new HostSpec("mytesthost2", Optional.empty())));
        Optional<NetworkPorts> portsCopy = info.getHosts().iterator().next().networkPorts();
        assertTrue(portsCopy.isPresent());
        assertEquals(list, portsCopy.get().allocations());
    }

    @Test
    public void testActivationOfUnpreparedSession() {
        // Needed so we can test that the original active session is still active after a failed activation
        var result = prepareAndActivateApp(testApp);
        long firstSession = result.prepareResult().sessionId();

        TimeoutBudget timeoutBudget = new TimeoutBudget(clock, Duration.ofSeconds(10));
        long sessionId = createSession(applicationId(), timeoutBudget, testAppJdiscOnly);
        exceptionRule.expect(IllegalArgumentException.class);
        exceptionRule.expectMessage("tenant:test1 Session 3 is not prepared");
        activate(applicationId(), sessionId, timeoutBudget);

        Session activeSession = applicationRepository.getActiveSession(applicationId()).get();
        assertEquals(firstSession, activeSession.getSessionId());
        assertEquals(ACTIVATE, activeSession.getStatus());
    }

    @Test
    public void testActivationTimesOut() {
        // Needed so we can test that the original active session is still active after a failed activation
        long firstSession = prepareAndActivateApp(testAppJdiscOnly).prepareResult().sessionId();

        long sessionId = createSession(applicationId(), timeoutBudget, testAppJdiscOnly);
        applicationRepository.prepare(sessionId, prepareParams());
        exceptionRule.expect(RuntimeException.class);
        exceptionRule.expectMessage("Timeout exceeded when trying to activate 'test1.testapp.default'");
        activate(applicationId(), sessionId, new TimeoutBudget(clock, Duration.ofSeconds(0)));

        Session activeSession = applicationRepository.getActiveSession(applicationId()).get();
        assertEquals(firstSession, activeSession.getSessionId());
        assertEquals(ACTIVATE, activeSession.getStatus());
    }

    @Test
    public void testActivationOfSessionCreatedFromNoLongerActiveSessionFails() {
        TimeoutBudget timeoutBudget = new TimeoutBudget(clock, Duration.ofSeconds(10));

        prepareAndActivateApp(testAppJdiscOnly);

        long sessionId2 = createSessionFromExisting(applicationId(), timeoutBudget);
        // Deploy and activate another session
        prepareAndActivateApp(testAppJdiscOnly);

        applicationRepository.prepare(sessionId2, prepareParams());
        exceptionRule.expect(ActivationConflictException.class);
        exceptionRule.expectMessage("app:test1.testapp.default This session 3 was prepared when session 2 was active, but session 4 has since become active: refusing to activate this session, please redeploy");
        activate(applicationId(), sessionId2, timeoutBudget);
    }

    @Test
    public void testPrepareAndActivateAlreadyActivatedSession() {
        var result = prepareAndActivateApp(testAppJdiscOnly);
        long sessionId = result.prepareResult().sessionId();

        exceptionRule.expect(IllegalArgumentException.class);
        exceptionRule.expectMessage("Session 2 for 'test1' is active");
        applicationRepository.prepare(sessionId, prepareParams());

        exceptionRule.expect(IllegalArgumentException.class);
        exceptionRule.expectMessage("app:test1.testapp.default Session 2 is already active");
        activate(applicationId(), sessionId, timeoutBudget);
    }

    @Test
    public void testThatPreviousSessionIsDeactivated() {
        prepareAndActivateApp(testAppJdiscOnly);
        Session firstSession = applicationRepository.getActiveSession(applicationId()).get();

        prepareAndActivateApp(testAppJdiscOnly);

        assertEquals(DEACTIVATE, firstSession.getStatus());
    }

    @Test
    public void testResolveForAppId() {
        Version vespaVersion = VespaModelFactory.createTestFactory().version();
        applicationRepository.prepareAndActivate(app1, new PrepareParams.Builder()
                .applicationId(applicationId())
                .vespaVersion(vespaVersion)
                .build());

        SimpletypesConfig config = resolve(applicationId(), vespaVersion);
        assertEquals(1337, config.intval());
    }

    @Test
    public void testResolveConfigForMultipleApps() {
        Version vespaVersion = VespaModelFactory.createTestFactory().version();
        applicationRepository.prepareAndActivate(app1, new PrepareParams.Builder()
                .applicationId(applicationId())
                .vespaVersion(vespaVersion)
                .build());

        ApplicationId appId2 = new ApplicationId.Builder()
                .tenant(tenant1)
                .applicationName("myapp2")
                .instanceName("default")
                .build();
        applicationRepository.prepareAndActivate(app2, new PrepareParams.Builder()
                .applicationId(appId2)
                .vespaVersion(vespaVersion)
                .build());

        SimpletypesConfig config = resolve(applicationId(), vespaVersion);
        assertEquals(1337, config.intval());

        SimpletypesConfig config2 = resolve(appId2, vespaVersion);
        assertEquals(1330, config2.intval());

        RequestHandler requestHandler = getRequestHandler(applicationId());
        assertTrue(requestHandler.hasApplication(applicationId(), Optional.of(vespaVersion)));
        assertNull(requestHandler.resolveApplicationId("doesnotexist"));
        assertEquals(new ApplicationId.Builder().tenant(tenant1).applicationName("testapp").build(),
                     requestHandler.resolveApplicationId("mytesthost")); // Host set in application package.
    }

    @Test
    public void testResolveMultipleVersions() {
        Version vespaVersion = VespaModelFactory.createTestFactory().version();
        applicationRepository.prepareAndActivate(app1, new PrepareParams.Builder()
                .applicationId(applicationId())
                .vespaVersion(vespaVersion)
                .build());

        SimpletypesConfig config = resolve(applicationId(), vespaVersion);
        assertEquals(1337, config.intval());

        // TODO: Revisit this test, I cannot see that we create a model for version 3.2.1
        config = resolve(applicationId(), new Version(3, 2, 1));
        assertEquals(1337, config.intval());
    }

    @Test
    public void testResolveForDeletedApp() {
        Version vespaVersion = VespaModelFactory.createTestFactory().version();
        applicationRepository.prepareAndActivate(app1, new PrepareParams.Builder()
                .applicationId(applicationId())
                .vespaVersion(vespaVersion)
                .build());

        SimpletypesConfig config = resolve(applicationId(), vespaVersion);
        assertEquals(1337, config.intval());

        applicationRepository.delete(applicationId());

        exceptionRule.expect(com.yahoo.vespa.config.server.NotFoundException.class);
        exceptionRule.expectMessage("No such application id: test1.testapp");
        resolve(applicationId(), vespaVersion);
    }

    private PrepareAndActivateResult prepareAndActivate(File application) {
        return applicationRepository.prepareAndActivate(application, prepareParams());
    }

    private void prepare(long sessionId) {
        applicationRepository.prepare(sessionId, prepareParams());
    }

    private PrepareAndActivateResult prepareAndActivateApp(File applicationPackage) {
        return prepareAndActivateApp(applicationPackage, prepareParams());
    }

    private PrepareAndActivateResult prepareAndActivateApp(File applicationPackage, PrepareParams prepareParams) {
        return applicationRepository.prepareAndActivate(applicationPackage, prepareParams);
    }

    private PrepareParams prepareParams() {
        return new PrepareParams.Builder().applicationId(applicationId()).build();
    }

    private ApplicationId applicationId() { return applicationId("testapp"); }

    private ApplicationId applicationId(String appName) {
        return ApplicationId.from(tenant1, ApplicationName.from(appName), InstanceName.defaultName());
    }

    private Tenant tenant() { return applicationRepository.getTenant(applicationId()); }

    private ApplicationMetaData getApplicationMetaData(ApplicationId applicationId, long sessionId) {
        Tenant tenant = tenantRepository.getTenant(applicationId.tenant());
        return applicationRepository.getMetadataFromLocalSession(tenant, sessionId);
    }

    /** Stores all added or set values for each metric and context. */
    static class MockMetric implements Metric {

        final Map<String, Map<Map<String, ?>, Number>> values = new HashMap<>();

        @Override
        public void set(String key, Number val, Metric.Context ctx) {
            values.putIfAbsent(key, new HashMap<>());
            values.get(key).put(((Context) ctx).point, val);
        }

        @Override
        public void add(String key, Number val, Metric.Context ctx) {
            values.putIfAbsent(key, new HashMap<>());
            values.get(key).merge(((Context) ctx).point, val, (a, b) -> a.longValue() + b.longValue());
        }

        @Override
        public Context createContext(Map<String, ?> properties) {
            return new Context(properties);
        }

        private record Context(Map<String, ?> point) implements Metric.Context {
            private Context(Map<String, ?> point) {
                this.point = Map.copyOf(point);
            }
        }

    }

    private SimpletypesConfig resolve(ApplicationId applicationId, Version vespaVersion) {
        String configId = "";
        RequestHandler requestHandler = getRequestHandler(applicationId);
        Class<SimpletypesConfig> clazz = SimpletypesConfig.class;
        ConfigResponse response = getConfigResponse(clazz, requestHandler, applicationId, vespaVersion, configId);
        return ConfigPayload.fromUtf8Array(response.getPayload()).toInstance(clazz, configId);
    }

    private <T extends ConfigInstance> ConfigResponse getConfigResponse(Class<T> clazz,
                                                                        RequestHandler applications,
                                                                        ApplicationId appId,
                                                                        Version vespaVersion,
                                                                        String configId) {
        return applications.resolveConfig(appId, new GetConfigRequest() {
            @Override
            public ConfigKey<T> getConfigKey() {
                return new ConfigKey<>(clazz, configId);
            }

            @Override
            public DefContent getDefContent() {
                return DefContent.fromClass(clazz);
            }

            @Override
            public Optional<VespaVersion> getVespaVersion() {
                return Optional.of(VespaVersion.fromString(vespaVersion.toFullString()));
            }

            @Override
            public boolean noCache() {
                return false;
            }

            @Override
            public String getRequestDefMd5() { return ""; }

            @Override
            public PayloadChecksum configPayloadChecksum() { return PayloadChecksum.empty(); }

        }, Optional.empty());
    }

    private RequestHandler getRequestHandler(ApplicationId applicationId) {
        return tenantRepository.getTenant(applicationId.tenant()).getRequestHandler();
    }

    private void activate(ApplicationId applicationId, long sessionId, TimeoutBudget timeoutBudget) {
        applicationRepository.activate(applicationRepository.getTenant(applicationId), sessionId, timeoutBudget, false);
    }

    private TenantMetaData tenantMetaData(Tenant tenant) {
        return applicationRepository.getTenantMetaData(tenant);
    }

    private long createSession(ApplicationId applicationId, TimeoutBudget timeoutBudget, File app) {
        return applicationRepository.createSession(applicationId, timeoutBudget, app, new BaseDeployLogger());
    }

    private long createSessionFromExisting(ApplicationId applicationId, TimeoutBudget timeoutBudget) {
        return applicationRepository.createSessionFromExisting(applicationId, false, timeoutBudget, new BaseDeployLogger());
    }

    private void assertApplicationData(long expectedActiveSesionId, long expectedLastDeployedSessionId) {
        TenantApplications applications = tenantRepository.getTenant(applicationId().tenant()).getApplicationRepo();
        ApplicationData applicationData = applications.applicationData(applicationId()).get();
        assertEquals(applicationId(), applicationData.applicationId());
        assertEquals(expectedActiveSesionId, applicationData.activeSession().get().longValue());
        assertEquals(expectedLastDeployedSessionId, applicationData.lastDeployedSession().get().longValue());
    }

}
