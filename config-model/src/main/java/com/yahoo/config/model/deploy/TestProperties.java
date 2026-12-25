// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.config.model.deploy;

import com.yahoo.config.model.api.ConfigServerSpec;
import com.yahoo.config.model.api.ContainerEndpoint;
import com.yahoo.config.model.api.EndpointCertificateSecrets;
import com.yahoo.config.model.api.ModelContext;
import com.yahoo.config.model.api.Quota;
import com.yahoo.config.model.api.TenantSecretStore;
import com.yahoo.config.model.api.TenantVault;
import com.yahoo.config.provision.ApplicationId;
import com.yahoo.config.provision.AthenzDomain;
import com.yahoo.config.provision.CloudAccount;
import com.yahoo.config.provision.ClusterSpec;
import com.yahoo.config.provision.DataplaneToken;
import com.yahoo.config.provision.HostName;
import com.yahoo.config.provision.OpenTelemetryConfiguration;

import java.net.URI;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import static com.yahoo.vespa.model.container.ApplicationContainerCluster.defaultHeapSizePercentageOfAvailableMemory;

/**
 * A test-only Properties class
 *
 * <p>Unfortunately this has to be placed in non-test source tree since lots of code already have test code (fix later)
 *
 * @author hakonhall
 * @author glebashnik
 */
public class TestProperties implements ModelContext.Properties, ModelContext.FeatureFlags {

    private boolean multitenant = false;
    private ApplicationId applicationId = ApplicationId.defaultId();
    private List<ConfigServerSpec> configServerSpecs = List.of();
    private boolean hostedVespa = false;
    private AthenzDomain tenantParentDomain = AthenzDomain.from("vespa.tenant");
    private Set<ContainerEndpoint> endpoints = Set.of();
    private boolean useDedicatedNodeForLogserver = false;
    private boolean earlyProvisioning = false;
    private String jvmGCOptions = null;
    private boolean firstTimeDeployment = false;
    private String responseSequencerType = "ADAPTIVE";
    private int responseNumThreads = 2;
    private Optional<EndpointCertificateSecrets> endpointCertificateSecrets = Optional.empty();
    private AthenzDomain athenzDomain;
    private Quota quota = Quota.unlimited();
    private boolean useAsyncMessageHandlingOnSchedule = true;
    private double feedConcurrency = 0.5;
    private double feedNiceness = 0.0;
    private int maxActivationInhibitedOutOfSyncGroups = 0;
    private List<TenantVault> tenantVaults = List.of();
    private List<TenantSecretStore> tenantSecretStores = List.of();
    private boolean allowDisableMtls = true;
    private List<X509Certificate> operatorCertificates = List.of();
    private double resourceLimitDisk = 0.75;
    private double resourceLimitMemory = 0.8;
    private double resourceLimitAddressSpace = 0.80;
    private int maxUnCommittedMemory = 123456;
    private List<String> environmentVariables = List.of();
    private int mbus_java_num_targets = 2;
    private int mbus_java_events_before_wakeup = 1;
    private int mbus_cpp_num_targets = 2;
    private int mbus_cpp_events_before_wakeup = 1;
    private int rpc_num_targets = 2;
    private int rpc_events_before_wakeup = 1;
    private int mbus_network_threads = 1;
    private final Map<String, Integer> heapSizePercentage = new HashMap<>();
    private CloudAccount cloudAccount = CloudAccount.unspecified();
    private boolean allowUserFilters = true;
    private List<DataplaneToken> dataplaneTokens;
    private int maxContentNodeMaintenanceOpConcurrency = -1;
    private final Map<ClusterSpec.Type, String> mallocImpl = new HashMap<>();
    private final Map<String, Integer> searchNodeInitializerThreads = new HashMap<>();
    private boolean useTriton = false;
    private boolean tritonShareOnnxSession = false;
    private boolean tritonOnnxPooling = false;
    private double tritonOnnxModelCostFactor = 1.5;
    private boolean useMlModelRegistry = false;
    private OptionalInt metricsProxyHeapSizeInMib = OptionalInt.empty();
    private OptionalInt metricsProxyAdminNodeHeapSizeInMib = OptionalInt.empty();
    private boolean ignoreConnectivityChecksAtStartup = false;
    private boolean skipConnectivityChecksAtStartup = false;
    private double searchNodeReservedMemoryFactor = 0.0;
    private int searchNodeReplayConcurrency = 1000;
    private int clusterControllerHeapManyNodesThreshold = 300;
    private double clusterControllerHeapAdjustmentFactorManyNodes = 0.75;
    private String allowStructFieldIndex = "allow_alone";
    private boolean requireStrictlyIncreasingClusterStateVersions = true;
    private boolean commerceDiscovery = false;
    private boolean enableLandlock = false;
    private boolean enableLegacyFeedHandler = true;
    private boolean productDiscovery = false;
    private boolean useMlModelImportCache = true;
    private boolean summaryCacheSizePerDocumentType = false;
    private boolean hostedEndpointTls13 = false;
    private OpenTelemetryConfiguration opentelemetrySdk = OpenTelemetrySettings.createDisabled();

    @Override public ModelContext.FeatureFlags featureFlags() { return this; }
    @Override public boolean multitenant() { return multitenant; }
    @Override public ApplicationId applicationId() { return applicationId; }
    @Override public List<ConfigServerSpec> configServerSpecs() { return configServerSpecs; }
    @Override public HostName loadBalancerName() { return null; }
    @Override public URI ztsUrl() { return null; }
    @Override public AthenzDomain tenantSecretDomain() { return null; }
    @Override public String athenzDnsSuffix() { return null; }
    @Override public AthenzDomain tenantParentDomain() { return tenantParentDomain; }
    @Override public boolean hostedVespa() { return hostedVespa; }
    @Override public Set<ContainerEndpoint> endpoints() { return endpoints; }
    @SuppressWarnings("removal")
    @Override public String jvmGCOptions(Optional<ClusterSpec.Type> clusterType, Optional<ClusterSpec.Id> clusterId) { return jvmGCOptions; }
    @Override public boolean isBootstrap() { return false; }
    @Override public boolean isFirstTimeDeployment() { return firstTimeDeployment; }
    @Override public boolean useDedicatedNodeForLogserver() { return useDedicatedNodeForLogserver; }
    @Override public Optional<EndpointCertificateSecrets> endpointCertificateSecrets() { return endpointCertificateSecrets; }
    @Override public Optional<AthenzDomain> athenzDomain() { return Optional.ofNullable(athenzDomain); }
    @Override public boolean earlyProvisioning() { return earlyProvisioning; }
    @Override public boolean useNonPublicEndpointForTest() { return true; }
    @Override public String responseSequencerType() { return responseSequencerType; }
    @Override public int defaultNumResponseThreads() { return responseNumThreads; }
    @Override public Quota quota() { return quota; }
    @Override public boolean useAsyncMessageHandlingOnSchedule() { return useAsyncMessageHandlingOnSchedule; }
    @Override public double feedConcurrency() { return feedConcurrency; }
    @Override public double feedNiceness() { return feedNiceness; }
    @Override public int maxActivationInhibitedOutOfSyncGroups() { return maxActivationInhibitedOutOfSyncGroups; }
    @Override public List<TenantVault> tenantVaults() { return tenantVaults; }
    @Override public List<TenantSecretStore> tenantSecretStores() { return tenantSecretStores; }
    @Override public boolean allowDisableMtls() { return allowDisableMtls; }
    @Override public List<X509Certificate> operatorCertificates() { return operatorCertificates; }
    @Override public double resourceLimitDisk() { return resourceLimitDisk; }
    @Override public double resourceLimitMemory() { return resourceLimitMemory; }
    @Override public double resourceLimitAddressSpace() { return resourceLimitAddressSpace; }
    @Override public int maxUnCommittedMemory() { return maxUnCommittedMemory; }
    @Override public List<String> environmentVariables() { return environmentVariables; }
    @Override public int mbusNetworkThreads() { return mbus_network_threads; }
    @Override public int mbusJavaRpcNumTargets() { return mbus_java_num_targets; }
    @Override public int mbusJavaEventsBeforeWakeup() { return mbus_java_events_before_wakeup; }
    @Override public int mbusCppRpcNumTargets() { return mbus_cpp_num_targets; }
    @Override public int mbusCppEventsBeforeWakeup() { return mbus_cpp_events_before_wakeup; }
    @Override public int rpcNumTargets() { return rpc_num_targets; }
    @Override public int heapSizePercentage(Optional<String> clusterId) {
        return heapSizePercentage.getOrDefault(clusterId.orElse(""), defaultHeapSizePercentageOfAvailableMemory);
    }
    @Override public int rpcEventsBeforeWakeup() { return rpc_events_before_wakeup; }
    @Override public CloudAccount getCloudAccount() { return cloudAccount; }
    @Override public boolean allowUserFilters() { return allowUserFilters; }
    @Override public List<DataplaneToken> dataplaneTokens() { return dataplaneTokens; }
    @Override public int maxContentNodeMaintenanceOpConcurrency() { return maxContentNodeMaintenanceOpConcurrency; }
    @Override public int searchNodeInitializerThreads(String clusterId) { return searchNodeInitializerThreads.getOrDefault(clusterId, 0); }
    @Override public String mallocImpl(Optional<ClusterSpec.Type> clusterType) {
        return clusterType.map(c -> mallocImpl.get(c)).orElse(null);
    }
    @Override public ModelContext.FeatureFlag<Boolean> useTritonFlag() { return () -> useTriton; }
    @Override public ModelContext.FeatureFlag<Boolean> tritonShareOnnxSessionFlag() { return () -> tritonShareOnnxSession; }
    @Override public ModelContext.FeatureFlag<Boolean> tritonOnnxPoolingFlag() { return () -> tritonOnnxPooling; }
    @Override public ModelContext.FeatureFlag<Double> tritonOnnxModelCostFactorFlag() { return () -> tritonOnnxModelCostFactor; }
    @Override public ModelContext.FeatureFlag<Boolean> useMlModelRegistryFlag() { return () -> useMlModelRegistry; }
    @Override public ModelContext.FeatureFlag<Integer> metricsProxyHeapSizeInMibFlag() { return () -> metricsProxyHeapSizeInMib.orElse(0); }
    @Override public OptionalInt metricsProxyAdminNodeHeapSizeInMib() { return metricsProxyAdminNodeHeapSizeInMib; }
    @Override public boolean ignoreConnectivityChecksAtStartup() { return ignoreConnectivityChecksAtStartup; }
    @Override public boolean skipConnectivityChecksAtStartup() { return skipConnectivityChecksAtStartup; }
    @Override public double searchNodeReservedMemoryFactor() { return searchNodeReservedMemoryFactor; }
    @Override public int searchNodeReplayConcurrency() { return searchNodeReplayConcurrency; }
    @Override public int clusterControllerHeapManyNodesThreshold() { return clusterControllerHeapManyNodesThreshold; }
    @Override public double clusterControllerHeapAdjustmentFactorManyNodes() { return clusterControllerHeapAdjustmentFactorManyNodes; }
    @Override public String allowStructFieldIndex() { return allowStructFieldIndex; }
    @Override public boolean requireStrictlyIncreasingClusterStateVersions() { return requireStrictlyIncreasingClusterStateVersions; }
    @Override public boolean commerceDiscovery() { return commerceDiscovery; }
    @Override public boolean enableLandlock() { return enableLandlock; }
    @Override public boolean enableLegacyFeedHandler() { return enableLegacyFeedHandler; }
    @Override public boolean productDiscovery() { return productDiscovery; }
    @Override public boolean useMlModelImportCache() { return useMlModelImportCache; }
    @Override public boolean summaryCacheSizePerDocumentType() { return summaryCacheSizePerDocumentType; }
    @Override public boolean hostedEndpointTls13() { return hostedEndpointTls13; }
    @Override public OpenTelemetryConfiguration opentelemetrySdk() { return opentelemetrySdk; }


    public TestProperties maxUnCommittedMemory(int maxUnCommittedMemory) {
        this.maxUnCommittedMemory = maxUnCommittedMemory;
        return this;
    }

    public TestProperties setFeedConcurrency(double feedConcurrency) {
        this.feedConcurrency = feedConcurrency;
        return this;
    }

    public TestProperties setFeedNiceness(double feedNiceness) {
        this.feedNiceness = feedNiceness;
        return this;
    }

    public TestProperties setHeapSizePercentage(String clusterId, int percentage) {
        this.heapSizePercentage.put(clusterId, percentage);
        return this;
    }

    public TestProperties setAsyncMessageHandlingOnSchedule(boolean value) {
        useAsyncMessageHandlingOnSchedule = value;
        return this;
    }

    public TestProperties setJvmGCOptions(String gcOptions) {
        jvmGCOptions = gcOptions;
        return this;
    }

    public TestProperties setResponseSequencerType(String type) {
        responseSequencerType = type;
        return this;
    }
    public TestProperties setFirstTimeDeployment(boolean firstTimeDeployment) {
        this.firstTimeDeployment = firstTimeDeployment;
        return this;
    }
    public TestProperties setResponseNumThreads(int numThreads) {
        responseNumThreads = numThreads;
        return this;
    }

    public TestProperties setApplicationId(ApplicationId applicationId) {
        this.applicationId = applicationId;
        return this;
    }

    public TestProperties setTenantParentDomain(AthenzDomain tenantParentDomain) {
        this.tenantParentDomain = tenantParentDomain;
        return this;
    }

    public TestProperties setHostedVespa(boolean hostedVespa) {
        this.hostedVespa = hostedVespa;
        return this;
    }

    public TestProperties setMultitenant(boolean multitenant) {
        this.multitenant = multitenant;
        return this;
    }

    public TestProperties setConfigServerSpecs(List<Spec> configServerSpecs) {
        this.configServerSpecs = List.copyOf(configServerSpecs);
        return this;
    }

    public TestProperties setUseDedicatedNodeForLogserver(boolean useDedicatedNodeForLogserver) {
        this.useDedicatedNodeForLogserver = useDedicatedNodeForLogserver;
        return this;
    }

    public TestProperties setEarlyProvisioning(boolean earlyProvisioning) {
        this.earlyProvisioning = earlyProvisioning;
        return this;
    }

    public TestProperties setEndpointCertificateSecrets(Optional<EndpointCertificateSecrets> endpointCertificateSecrets) {
        this.endpointCertificateSecrets = endpointCertificateSecrets;
        return this;
    }

    public TestProperties setAthenzDomain(AthenzDomain domain) {
        this.athenzDomain = domain;
        return this;
    }

    public TestProperties setQuota(Quota quota) {
        this.quota = quota;
        return this;
    }

    public TestProperties maxActivationInhibitedOutOfSyncGroups(int nGroups) {
        maxActivationInhibitedOutOfSyncGroups = nGroups;
        return this;
    }

    public TestProperties setTenantVaults(List<TenantVault> tenantVaults) {
        this.tenantVaults = List.copyOf(tenantVaults);
        return this;
    }

    public TestProperties setTenantSecretStores(List<TenantSecretStore> secretStores) {
        this.tenantSecretStores = List.copyOf(secretStores);
        return this;
    }

    public TestProperties allowDisableMtls(boolean value) {
        this.allowDisableMtls = value;
        return this;
    }

    public TestProperties setOperatorCertificates(List<X509Certificate> operatorCertificates) {
        this.operatorCertificates = List.copyOf(operatorCertificates);
        return this;
    }

    public TestProperties setResourceLimitDisk(double value) {
        this.resourceLimitDisk = value;
        return this;
    }

    public TestProperties setResourceLimitMemory(double value) {
        this.resourceLimitMemory = value;
        return this;
    }

    public TestProperties setResourceLimitAddressSpace(double value) {
        this.resourceLimitAddressSpace = value;
        return this;
    }

    public TestProperties setEnvironmentVariables(List<String> value) {
        this.environmentVariables = value;
        return this;
    }

    public TestProperties setMbusNetworkThreads(int value) {
        this.mbus_network_threads = value;
        return this;
    }
    public TestProperties setMbusJavaRpcNumTargets(int value) {
        this.mbus_java_num_targets = value;
        return this;
    }
    public TestProperties setMbusJavaEventsBeforeWakeup(int value) {
        this.mbus_java_events_before_wakeup = value;
        return this;
    }
    public TestProperties setMbusCppEventsBeforeWakeup(int value) {
        this.mbus_cpp_events_before_wakeup = value;
        return this;
    }
    public TestProperties setMbusCppRpcNumTargets(int value) {
        this.mbus_cpp_num_targets = value;
        return this;
    }
    public TestProperties setRpcNumTargets(int value) {
        this.rpc_num_targets = value;
        return this;
    }
    public TestProperties setRpcEventsBeforeWakeup(int value) {
        this.rpc_events_before_wakeup = value;
        return this;
    }

    public TestProperties setCloudAccount(CloudAccount cloudAccount) {
        this.cloudAccount = Objects.requireNonNull(cloudAccount);
        return this;
    }

    public TestProperties setAllowUserFilters(boolean b) { this.allowUserFilters = b; return this; }

    public TestProperties setDataplaneTokens(Collection<DataplaneToken> tokens) {
        this.dataplaneTokens = List.copyOf(tokens);
        return this;
    }

    public TestProperties setContainerEndpoints(Set<ContainerEndpoint> containerEndpoints) {
        this.endpoints = containerEndpoints;
        return this;
    }

    public TestProperties setMaxContentNodeMaintenanceOpConcurrency(int maxConcurrency) {
        this.maxContentNodeMaintenanceOpConcurrency = maxConcurrency;
        return this;
    }

    public TestProperties setMetricsProxyHeapSizeInMib(int value) {
        this.metricsProxyHeapSizeInMib = OptionalInt.of(value);
        return this;
    }

    public TestProperties setMetricsProxyAdminNodeHeapSizeInMib(int value) {
        this.metricsProxyAdminNodeHeapSizeInMib = OptionalInt.of(value);
        return this;
    }

    public TestProperties setMallocImpl(ClusterSpec.Type clusterType, String mallocImpl) {
        this.mallocImpl.put(clusterType, mallocImpl);
        return this;
    }

    public TestProperties setSearchNodeInitializerThreads(int value, String clusterId) {
        this.searchNodeInitializerThreads.put(clusterId, value);
        return this;
    }

    public TestProperties setUseTriton(boolean value) {
        this.useTriton = value;
        return this;
    }

    public TestProperties setTritonShareOnnxSession(boolean value) {
        this.tritonShareOnnxSession = value;
        return this;
    }

    public TestProperties setTritonOnnxPooling(boolean value) {
        this.tritonOnnxPooling = value;
        return this;
    }

    public TestProperties setClusterControllerHeapManyNodesThreshold(int value) {
        this.clusterControllerHeapManyNodesThreshold = value;
        return this;
    }

    public TestProperties setClusterControllerHeapAdjustmentFactorManyNodes(double value) {
        this.clusterControllerHeapAdjustmentFactorManyNodes = value;
        return this;
    }

    public TestProperties setTritonOnnxModelCostFactor(double value) {
        this.tritonOnnxModelCostFactor = value;
        return this;
    }

    public TestProperties setUseMlModelRegistry(boolean value) {
        this.useMlModelRegistry = value;
        return this;
    }

    public TestProperties setIgnoreConnectivityChecksAtStartup(boolean value) {
        this.ignoreConnectivityChecksAtStartup = value;
        return this;
    }

    public TestProperties setSkipConnectivityChecksAtStartup(boolean value) {
        this.skipConnectivityChecksAtStartup = value;
        return this;
    }

    public TestProperties setSearchNodeReservedMemoryFactor(double value) {
        this.searchNodeReservedMemoryFactor = value;
        return this;
    }

    public TestProperties setSearchNodeReplayConcurrency(int value) {
        this.searchNodeReplayConcurrency = value;
        return this;
    }

    public TestProperties allowStructFieldIndex(String value) {
        this.allowStructFieldIndex = value;
        return this;
    }

    public TestProperties commerceDiscovery(boolean value) {
        this.commerceDiscovery = value;
        return this;
    }

    public TestProperties enableLandlock(boolean value) {
        this.enableLandlock = value;
        return this;
    }

    public TestProperties enableLegacyFeedHandler(boolean value) {
        this.enableLegacyFeedHandler = value;
        return this;
    }

    public TestProperties productDiscovery(boolean value) {
        this.productDiscovery = value;
        return this;
    }

    public TestProperties hostedEndpointTls13(boolean value) {
        this.hostedEndpointTls13 = value;
        return this;
    }

    public TestProperties useMlModelImportCache(boolean value) {
        this.useMlModelImportCache = value;
        return this;
    }

    public TestProperties summaryCacheSizePerDocumentType(boolean value) {
        this.summaryCacheSizePerDocumentType = value;
        return this;
    }

    public TestProperties opentelemetrySdk(OpenTelemetryConfiguration value) {
        this.opentelemetrySdk = value;
        return this;
    }

    public TestProperties requireStrictlyIncreasingClusterStateVersions(boolean value) {
        this.requireStrictlyIncreasingClusterStateVersions = value;
        return this;
    }

    public static class Spec implements ConfigServerSpec {

        private final String hostName;
        private final int configServerPort;
        private final int zooKeeperPort;

        public String getHostName() {
            return hostName;
        }

        public int getConfigServerPort() {
            return configServerPort;
        }

        public int getZooKeeperPort() {
            return zooKeeperPort;
        }

        @Override
        public boolean equals(Object o) {
            if (o instanceof ConfigServerSpec rhsSpec) {

                return hostName.equals(rhsSpec.getHostName()) &&
                        configServerPort == rhsSpec.getConfigServerPort() &&
                        zooKeeperPort == rhsSpec.getZooKeeperPort();
            } else {
                return false;
            }
        }

        @Override
        public int hashCode() {
            return hostName.hashCode();
        }

        public Spec(String hostName, int configServerPort, int zooKeeperPort) {
            this.hostName = hostName;
            this.configServerPort = configServerPort;
            this.zooKeeperPort = zooKeeperPort;
        }
    }

    public static class OpenTelemetrySettings implements OpenTelemetryConfiguration {
        private final boolean enabled;
        private final double samplingRatio;

        public static OpenTelemetrySettings createDisabled() {
            return new OpenTelemetrySettings(false, null);
        }

        public OpenTelemetrySettings(Boolean enabled, Double samplingRatio) {
            this.enabled = enabled != null && enabled;
            this.samplingRatio = samplingRatio != null ? samplingRatio : 1.0;
        }

        @Override public boolean enabled()      { return enabled; }
        @Override public double samplingRatio() { return samplingRatio; }
    }

}
