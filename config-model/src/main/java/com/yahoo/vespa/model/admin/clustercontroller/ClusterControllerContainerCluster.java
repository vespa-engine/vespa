// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.admin.clustercontroller;

import com.yahoo.config.model.api.Reindexing;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.config.model.producer.TreeConfigProducer;
import com.yahoo.config.provision.ClusterSpec;
import com.yahoo.search.config.QrStartConfig;
import com.yahoo.vespa.model.container.ContainerCluster;
import com.yahoo.vespa.model.container.PlatformBundles;

import java.nio.file.Path;
import java.util.Set;

/**
 * Container cluster for cluster-controller containers.
 *
 * @author gjoranv
 * @author Bjorn Seime
 */
public class ClusterControllerContainerCluster extends ContainerCluster<ClusterControllerContainer> {

    private static final Set<Path> UNNECESSARY_BUNDLES = Set.copyOf(PlatformBundles.VESPA_SECURITY_BUNDLES);

    private static final int BASE_HEAP_SIZE_MIB = 128;
    private static final int MAX_HEAP_SIZE_MIB = 1000;
    private static final int NODE_COUNT_STEP = 50;
    private static final int HEAP_DIVISOR = 300;

    private final ReindexingContext reindexingContext;

    private int totalNumberOfContentNodes = 0;

    public ClusterControllerContainerCluster(
            TreeConfigProducer<?> parent, String subId, String name, DeployState deployState) {
        super(parent, subId, name, deployState, false);
        addDefaultHandlersWithVip();
        this.reindexingContext = createReindexingContext(deployState);
        setJvmGCOptions(deployState.getProperties().jvmGCOptionsFlag()
                                .withClusterType(ClusterSpec.Type.admin)
                                .withClusterId(ClusterSpec.Id.from(name))
                                .value());
        if (isHostedVespa())
            addAccessLog("controller");
    }

    @Override
    protected Set<Path> unnecessaryPlatformBundles() { return UNNECESSARY_BUNDLES; }

    @Override protected boolean messageBusEnabled() { return false; }

    @Override
    public void getConfig(QrStartConfig.Builder builder) {
        super.getConfig(builder);

        builder.jvm.heapsize(calculateHeapSize());
    }

    public void updateNodeCount(int nodes) {
        totalNumberOfContentNodes += nodes;
    }

    private int calculateHeapSize() {
        if (!isHostedVespa) return BASE_HEAP_SIZE_MIB;

        return Math.min(BASE_HEAP_SIZE_MIB + calculateJvmHeapAdjustment(), MAX_HEAP_SIZE_MIB);
    }

    // Memory usage grows quadratically with the number of content nodes. Measurements show that
    // ~300 nodes need at least 400 MiB and 370 nodes need at least 550 MiB, which fits 128 + n^2/325;
    // HEAP_DIVISOR of 300 gives some headroom.
    // Node count is rounded up to a multiple of NODE_COUNT_STEP to avoid heap changes on small
    // changes in node count, and small clusters (<= NODE_COUNT_STEP nodes) get the base heap size.
    private int calculateJvmHeapAdjustment() {
        int nodes = totalNumberOfContentNodes;
        if (nodes <= NODE_COUNT_STEP) return 0;

        long roundedNodes = (long) Math.ceil((double) nodes / NODE_COUNT_STEP) * NODE_COUNT_STEP;
        return (int) (roundedNodes * roundedNodes / HEAP_DIVISOR);
    }

    public ReindexingContext reindexingContext() { return reindexingContext; }

    private static ReindexingContext createReindexingContext(DeployState deployState) {
        return new ReindexingContext(deployState.reindexing().orElse(Reindexing.DISABLED_INSTANCE));
    }

}
