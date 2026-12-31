// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.config.server.rpc.security;

import com.yahoo.cloud.config.LbServicesConfig;
import com.yahoo.cloud.config.SentinelConfig;
import com.yahoo.config.FileReference;
import com.yahoo.config.provision.ApplicationId;
import com.yahoo.config.provision.HostName;
import com.yahoo.config.provision.NodeType;
import com.yahoo.config.provision.security.NodeIdentifier;
import com.yahoo.config.provision.security.NodeIdentifierException;
import com.yahoo.config.provision.security.NodeIdentity;
import com.yahoo.jrt.Request;
import com.yahoo.jrt.StringValue;
import com.yahoo.jrt.Target;
import com.yahoo.jrt.Values;
import com.yahoo.security.KeyAlgorithm;
import com.yahoo.security.KeyUtils;
import com.yahoo.security.SignatureAlgorithm;
import com.yahoo.security.X509CertificateBuilder;
import com.yahoo.security.tls.CapabilityMode;
import com.yahoo.security.tls.CapabilitySet;
import com.yahoo.security.tls.ConnectionAuthContext;
import com.yahoo.slime.Cursor;
import com.yahoo.slime.JsonFormat;
import com.yahoo.slime.Slime;
import com.yahoo.vespa.config.ConfigKey;
import com.yahoo.vespa.config.server.RequestHandler;
import com.yahoo.vespa.config.server.host.HostRegistry;
import com.yahoo.vespa.config.server.rpc.RequestHandlerProvider;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExpectedException;
import org.mockito.ArgumentCaptor;

import javax.security.auth.x500.X500Principal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;

import static java.time.temporal.ChronoUnit.DAYS;
import static org.hamcrest.core.IsInstanceOf.instanceOf;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author bjorncs
 */
public class MultiTenantRpcAuthorizerTest {

    private static final List<X509Certificate> PEER_CERTIFICATE_CHAIN = List.of(createDummyCertificate());
    private static final ApplicationId APPLICATION_ID = ApplicationId.from("mytenant", "myapplication", "default");
    private static final ApplicationId EVIL_APP_ID = ApplicationId.from("malice", "malice-app", "default");
    private static final HostName HOSTNAME = HostName.of("myhostname");
    private static final FileReference FILE_REFERENCE = new FileReference("myfilereference");

    @SuppressWarnings("deprecation")
    @Rule
    public ExpectedException exceptionRule = ExpectedException.none();

    @Test
    public void configserver_can_access_files_and_config() throws InterruptedException, ExecutionException {
        RpcAuthorizer authorizer = createAuthorizer(new NodeIdentity.Builder(NodeType.config).build(),
                                                    new HostRegistry());

        Request configRequest = createConfigRequest(new ConfigKey<>("name", "configid", "namespace"), HOSTNAME);
        authorizer.authorizeConfigRequest(configRequest)
                .get();

        Request fileRequest = createFileRequest(FILE_REFERENCE);
        authorizer.authorizeFileRequest(fileRequest)
                .get();
    }

    @Test
    public void tenant_node_can_access_its_own_files_and_config() throws ExecutionException, InterruptedException {
        NodeIdentity identity = new NodeIdentity.Builder(NodeType.tenant)
                .applicationId(APPLICATION_ID)
                .build();

        HostRegistry hostRegistry = new HostRegistry();
        hostRegistry.update(APPLICATION_ID, List.of(HOSTNAME.value()));

        RpcAuthorizer authorizer = createAuthorizer(identity, hostRegistry);

        Request configRequest = createConfigRequest(new ConfigKey<>("name", "configid", "namespace"), HOSTNAME);
        authorizer.authorizeConfigRequest(configRequest)
                .get();

        Request fileRequest = createFileRequest(FILE_REFERENCE);
        authorizer.authorizeFileRequest(fileRequest)
                .get();
    }

    @Test
    public void proxy_node_can_access_lbservice_config() throws ExecutionException, InterruptedException {
        RpcAuthorizer authorizer = createAuthorizer(new NodeIdentity.Builder(NodeType.proxy).build(), new HostRegistry());

        Request configRequest = createConfigRequest(
                new ConfigKey<>(LbServicesConfig.CONFIG_DEF_NAME, "*", LbServicesConfig.CONFIG_DEF_NAMESPACE),
                HOSTNAME);
        authorizer.authorizeConfigRequest(configRequest)
                .get();
    }

    @Test
    public void tenant_node_cannot_access_lbservice_config() throws ExecutionException, InterruptedException {
        RpcAuthorizer authorizer = createAuthorizer(new NodeIdentity.Builder(NodeType.tenant).build(), new HostRegistry());

        Request configRequest = createConfigRequest(
                new ConfigKey<>(LbServicesConfig.CONFIG_DEF_NAME, "*", LbServicesConfig.CONFIG_DEF_NAMESPACE),
                HOSTNAME);

        exceptionRule.expectMessage("Node with type 'tenant' is not allowed to access global config [name=cloud.config.lb-services,configId=*]");
        exceptionRule.expectCause(instanceOf(AuthorizationException.class));

        authorizer.authorizeConfigRequest(configRequest)
                .get();
    }

    @Test
    public void tenant_node_cannot_access_other_files() throws ExecutionException, InterruptedException {
        NodeIdentity identity = new NodeIdentity.Builder(NodeType.tenant)
                .applicationId(APPLICATION_ID)
                .build();

        HostRegistry hostRegistry = new HostRegistry();
        hostRegistry.update(APPLICATION_ID, List.of(HOSTNAME.value()));

        RpcAuthorizer authorizer = createAuthorizer(identity, hostRegistry);

        Request fileRequest = createFileRequest(new FileReference("other-file-reference"));

        exceptionRule.expectMessage("Peer is not allowed to access file reference other-file-reference. Peer is owned by mytenant.myapplication. File references owned by this application: [file 'myfilereference']");
        exceptionRule.expectCause(instanceOf(AuthorizationException.class));

        try {
            authorizer.authorizeFileRequest(fileRequest).get();
        } finally {
            // Denial must be sent back to the client immediately, as a permanent (non-timeout) error -
            // this is what allows FileReferenceDownloader/FileAcquirerImpl to fail fast instead of retrying.
            verify(fileRequest).setError(eq(MultiTenantRpcAuthorizer.JrtErrorCode.UNAUTHORIZED.code), anyString());
            verify(fileRequest).returnRequest();
        }
    }

    @Test
    public void tenant_node_cannot_access_dot_file_reference() throws ExecutionException, InterruptedException {
        // A request for a file reference not registered to the peer's own application is denied regardless of its value.
        NodeIdentity identity = new NodeIdentity.Builder(NodeType.tenant)
                .applicationId(APPLICATION_ID)
                .build();

        HostRegistry hostRegistry = new HostRegistry();
        hostRegistry.update(APPLICATION_ID, List.of(HOSTNAME.value()));

        RpcAuthorizer authorizer = createAuthorizer(identity, hostRegistry);

        Request fileRequest = createFileRequest(new FileReference("."));

        exceptionRule.expectCause(instanceOf(AuthorizationException.class));

        try {
            authorizer.authorizeFileRequest(fileRequest).get();
        } finally {
            verify(fileRequest).setError(eq(MultiTenantRpcAuthorizer.JrtErrorCode.UNAUTHORIZED.code), anyString());
            verify(fileRequest).returnRequest();
        }
    }

    @Test
    public void tenant_node_cannot_access_other_config() throws ExecutionException, InterruptedException {
        NodeIdentity identity = new NodeIdentity.Builder(NodeType.tenant)
                .applicationId(EVIL_APP_ID)
                .build();

        HostRegistry hostRegistry = new HostRegistry();
        hostRegistry.update(APPLICATION_ID, List.of(HOSTNAME.value()));

        RpcAuthorizer authorizer = createAuthorizer(identity, hostRegistry);

        Request configRequest = createConfigRequest(new ConfigKey<>("name", "configid", "namespace"), HOSTNAME);

        exceptionRule.expectMessage("Peer is not allowed to access config owned by mytenant.myapplication. Peer is owned by malice.malice-app");
        exceptionRule.expectCause(instanceOf(AuthorizationException.class));

        try {
            authorizer.authorizeConfigRequest(configRequest).get();
        } finally {
            ArgumentCaptor<String> errorMessage = ArgumentCaptor.forClass(String.class);
            verify(configRequest).setError(eq(MultiTenantRpcAuthorizer.JrtErrorCode.UNAUTHORIZED.code), errorMessage.capture());
            verify(configRequest).returnRequest();
            // Error message returned to client should not include tenant or application name
            assertFalse(errorMessage.getValue(), errorMessage.getValue().contains(APPLICATION_ID.tenant().value()));
            assertFalse(errorMessage.getValue(), errorMessage.getValue().contains(APPLICATION_ID.application().value()));
        }
    }

    @Test
    public void tenant_node_must_be_registered_in_host_registry() throws ExecutionException, InterruptedException {
        NodeIdentity identity = new NodeIdentity.Builder(NodeType.tenant)
                .applicationId(EVIL_APP_ID)
                .build();

        HostRegistry hostRegistry = new HostRegistry();

        RpcAuthorizer authorizer = createAuthorizer(identity, hostRegistry);

        Request configRequest = createConfigRequest(new ConfigKey<>("name", "configid", "namespace"), HOSTNAME);

        exceptionRule.expectMessage("Host 'myhostname' not found in host registry");
        exceptionRule.expectCause(instanceOf(AuthorizationException.class));

        authorizer.authorizeConfigRequest(configRequest)
                .get();
    }

    @Test
    public void tenant_must_have_a_request_handler() throws ExecutionException, InterruptedException {
        NodeIdentity identity = new NodeIdentity.Builder(NodeType.tenant)
                .applicationId(EVIL_APP_ID)
                .build();

        HostRegistry hostRegistry = new HostRegistry();
        hostRegistry.update(EVIL_APP_ID, List.of(HOSTNAME.value()));

        RpcAuthorizer authorizer = createAuthorizer(identity, hostRegistry);

        Request configRequest = createConfigRequest(new ConfigKey<>("name", "configid", "namespace"), HOSTNAME);

        exceptionRule.expectMessage("No handler exists for tenant 'malice'");
        exceptionRule.expectCause(instanceOf(AuthorizationException.class));

        authorizer.authorizeConfigRequest(configRequest)
                .get();
    }

    @Test
    public void tenant_node_not_in_hostregistry_allowed_to_access_sentinel_config() throws ExecutionException, InterruptedException {
        NodeIdentity identity = new NodeIdentity.Builder(NodeType.tenant)
                .applicationId(APPLICATION_ID)
                .build();

        HostRegistry hostRegistry = new HostRegistry();

        RpcAuthorizer authorizer = createAuthorizer(identity, hostRegistry);

        Request configRequest = createConfigRequest(new ConfigKey<>(SentinelConfig.CONFIG_DEF_NAME, "configid", SentinelConfig.CONFIG_DEF_NAMESPACE), HOSTNAME);

        authorizer.authorizeConfigRequest(configRequest)
                .get();
    }


    private static RpcAuthorizer createAuthorizer(NodeIdentity identity, HostRegistry hostRegistry) {
        return new MultiTenantRpcAuthorizer(
                new StaticNodeIdentifier(identity),
                hostRegistry,
                createRequestHandlerProviderMock(),
                new DirectExecutor());
    }

    private static Request createConfigRequest(ConfigKey<?> configKey, HostName hostName) {
        return mockJrtRpcRequest(createConfigPayload(configKey, hostName.value()));
    }

    private static Request createFileRequest(FileReference fileReference) {
        return mockJrtRpcRequest(fileReference.value());
    }

    private static RequestHandlerProvider createRequestHandlerProviderMock() {
        RequestHandler requestHandler = mock(RequestHandler.class);
        when(requestHandler.hasApplication(APPLICATION_ID, Optional.empty())).thenReturn(true);
        when(requestHandler.resolveApplicationId(HOSTNAME.value())).thenReturn(APPLICATION_ID);
        when(requestHandler.listFileReferences(APPLICATION_ID)).thenReturn(Set.of(FILE_REFERENCE));

        RequestHandlerProvider handlerProvider = mock(RequestHandlerProvider.class);
        when(handlerProvider.getRequestHandler(APPLICATION_ID.tenant())).thenReturn(Optional.of(requestHandler));
        when(handlerProvider.getRequestHandler(EVIL_APP_ID.tenant())).thenReturn(Optional.empty());
        return handlerProvider;
    }

    private static Request mockJrtRpcRequest(String payload) {
        ConnectionAuthContext authContext =
                new ConnectionAuthContext(PEER_CERTIFICATE_CHAIN, CapabilitySet.all(), Set.of(), CapabilityMode.ENFORCE);
        Target target = mock(Target.class);
        when(target.connectionAuthContext()).thenReturn(authContext);
        Request request = mock(Request.class);
        when(request.target()).thenReturn(target);
        Values values = new Values();
        values.add(new StringValue(payload));
        when(request.parameters()).thenReturn(values);
        return request;
    }

    private static String createConfigPayload(ConfigKey<?> configKey, String hostname) {
        Slime data = new Slime();
        Cursor request = data.setObject();
        request.setString("defName", configKey.getName());
        request.setString("defNamespace", configKey.getNamespace());
        request.setString("defMD5", "");
        request.setString("configId", configKey.getConfigId());
        request.setString("clientHostname", hostname);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            new JsonFormat(false).encode(out, data);
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static X509Certificate createDummyCertificate() {
        return X509CertificateBuilder.fromKeypair(
                KeyUtils.generateKeypair(KeyAlgorithm.EC),
                new X500Principal("CN=" + HOSTNAME),
                Instant.EPOCH,
                Instant.EPOCH.plus(1, DAYS),
                SignatureAlgorithm.SHA256_WITH_ECDSA,
                BigInteger.ONE)
                .build();
    }

    private static class DirectExecutor implements Executor {

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }

    private static class StaticNodeIdentifier implements NodeIdentifier {
        final NodeIdentity identity;

        StaticNodeIdentifier(NodeIdentity identity) {
            this.identity = identity;
        }

        @Override
        public NodeIdentity identifyNode(List<X509Certificate> peerCertificateChain) throws NodeIdentifierException {
            return identity;
        }
    }

}
