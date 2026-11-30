// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.config.model.provision;

import com.yahoo.config.model.api.ApplicationClusterEndpoint;
import com.yahoo.config.model.api.ContainerEndpoint;
import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.config.model.deploy.TestProperties;
import com.yahoo.config.provision.ClusterSpec;
import com.yahoo.vespa.model.test.VespaModelTester;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies which clusters are collected for early provisioning, see
 * {@link com.yahoo.config.model.builder.xml.ConfigModelBuilder#collectAllocationRequests},
 * and that they are equal to those prepared.
 *
 * @author hakonhall
 */
public class EarlyProvisioningTest {

    @Test
    void containerAndContentWithImplicitAdmin() {
        assertPrepares("""
                       <?xml version='1.0' encoding='utf-8' ?>
                       <services>
                         <container version='1.0' id='foo'>
                           <nodes count='2'/>
                         </container>
                         <content version='1.0' id='bar'>
                           <redundancy>2</redundancy>
                           <documents>
                             <document type='type1' mode='index'/>
                           </documents>
                           <nodes count='2'/>
                         </content>
                       </services>
                       """,
                       10,
                       "container.foo", "admin.logserver", "content.bar", "admin.cluster-controllers");
    }

    @Test
    void severalContainerAndContentClusters() {
        assertPrepares("""
                       <?xml version='1.0' encoding='utf-8' ?>
                       <services>
                         <container version='1.0' id='foo'>
                           <nodes count='2'/>
                         </container>
                         <content version='1.0' id='bar'>
                           <redundancy>2</redundancy>
                           <documents>
                             <document type='type1' mode='index'/>
                           </documents>
                           <nodes count='2'/>
                         </content>
                         <content version='1.0' id='baz'>
                           <redundancy>2</redundancy>
                           <documents>
                             <document type='type1' mode='index'/>
                           </documents>
                           <nodes count='2'/>
                         </content>
                         <container version='1.0' id='qux'>
                           <nodes count='2'/>
                         </container>
                       </services>
                       """,
                       12,
                       "container.foo", "container.qux", "admin.logserver", "content.bar", "admin.cluster-controllers", "content.baz");
    }

    @Test
    void dedicatedSlobroksAndLogserver() {
        assertPrepares("""
                       <?xml version='1.0' encoding='utf-8' ?>
                       <services>
                         <admin version='4.0'>
                           <slobroks>
                             <nodes count='3' dedicated='true'/>
                           </slobroks>
                           <logservers>
                             <nodes count='1' dedicated='true'/>
                           </logservers>
                         </admin>
                         <container version='1.0' id='foo'>
                           <nodes count='2'/>
                         </container>
                       </services>
                       """,
                       10,
                       "container.foo", "admin.slobroks", "admin.logserver");
    }

    /**
     * Builds a hosted model of the given services with early provisioning, and verifies that the expected
     * clusters are passed to prepare(), and that earlyPrepare() is passed equal clusters in the same order.
     *
     * @param expectedClusters the clusters passed to earlyPrepare(), and to prepare() during the build, in order,
     *                         each as "type.id"
     */
    private static void assertPrepares(String services, int hosts, String... expectedClusters) {
        var tester = new VespaModelTester();
        tester.setModelProperties(new TestProperties().setEarlyProvisioning(true));
        tester.useDedicatedNodeForLogserver(true); // the default of ModelContext.Properties, unlike the tester's
        tester.addHosts(hosts);

        String containerPrefix = ClusterSpec.Type.container + ".";
        Set<ContainerEndpoint> endpoints = Stream.of(expectedClusters)
                .filter(cluster -> cluster.startsWith(containerPrefix))
                .map(cluster -> cluster.substring(containerPrefix.length()))
                .map(id -> new ContainerEndpoint(id, ApplicationClusterEndpoint.Scope.zone, List.of(id + ".example.invalid")))
                .collect(Collectors.toSet());
        tester.createModel(services, true, new DeployState.Builder().endpoints(endpoints));

        assertTrue(tester.earlyPrepareHasBeenCalled(), "Expected exactly one earlyPrepare() call");
        List<ClusterSpec> prepareRequests = tester.prepareRequests();
        assertEquals(List.of(expectedClusters), typesAndIdsOf(prepareRequests), "Clusters passed to prepare()");
        // The type and ID identifies a cluster, but the whole cluster must be equal
        assertEquals(prepareRequests, tester.earlyPrepareRequests(), "Clusters passed to earlyPrepare()");
    }

    private static List<String> typesAndIdsOf(List<ClusterSpec> clusters) {
        return clusters.stream().map(cluster -> cluster.type() + "." + cluster.id().value()).toList();
    }

}
