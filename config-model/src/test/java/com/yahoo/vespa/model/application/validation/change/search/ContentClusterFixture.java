// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation.change.search;

import com.yahoo.config.model.deploy.DeployState;
import com.yahoo.config.model.deploy.TestDeployState;
import com.yahoo.config.model.deploy.TestProperties;
import com.yahoo.config.provision.ClusterSpec;
import com.yahoo.documentmodel.NewDocumentType;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.application.validation.Validation;
import com.yahoo.vespa.model.application.validation.change.VespaConfigChangeAction;
import com.yahoo.vespa.model.content.cluster.ContentCluster;
import com.yahoo.vespa.model.content.utils.ContentClusterBuilder;
import com.yahoo.vespa.model.content.utils.ContentClusterUtils;
import com.yahoo.vespa.model.content.utils.DocType;
import com.yahoo.vespa.model.content.utils.SchemaBuilder;
import com.yahoo.vespa.model.search.DocumentDatabase;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test fixture to set up current and next content clusters used for change validation.
 *
 * @author geirst
 */
public abstract class ContentClusterFixture {

    protected ContentCluster currentCluster;
    protected ContentCluster nextCluster;

    public ContentClusterFixture(String currentSd, String nextSd) {
        currentCluster = createCluster(currentSd);
        nextCluster = createCluster(nextSd);
    }

    protected ContentClusterFixture(ContentCluster currentCluster, ContentCluster nextCluster) {
        this.currentCluster = currentCluster;
        this.nextCluster = nextCluster;
    }

    public ContentClusterFixture(String entireSd) {
        currentCluster = createClusterFromEntireSd(entireSd);
        nextCluster = createClusterFromEntireSd(entireSd);
    }

    protected static ContentCluster createClusterFromEntireSd(String sdContent) {
        return new ContentClusterBuilder().build(ContentClusterUtils.createMockRoot(List.of(sdContent)));
    }

    private static ContentCluster createCluster(String sdContent) {
        return new ContentClusterBuilder().build(
                ContentClusterUtils.createMockRoot(
                        List.of(new SchemaBuilder().content(sdContent).build())));
    }

    protected static ContentCluster createCluster(String sdContent, DocType docType, TestProperties properties) {
        return new ContentClusterBuilder().docTypes(List.of(docType)).build(
                ContentClusterUtils.createMockRoot(
                        List.of(new SchemaBuilder().content(sdContent).build()),
                        TestDeployState.createBuilder().properties(properties)));
    }

    protected DocumentDatabase currentDb() {
        return currentCluster.getSearch().getSearchCluster().getDocumentDbs().get(0);
    }

    protected NewDocumentType currentDocType() {
        return currentCluster.getDocumentDefinitions().get("test");
    }

    protected DocumentDatabase nextDb() {
        return nextCluster.getSearch().getSearchCluster().getDocumentDbs().get(0);
    }

    protected NewDocumentType nextDocType() {
        return nextCluster.getDocumentDefinitions().get("test");
    }

    protected IndexingScriptChangeValidator validatorOf(String cluster) {
        var current = currentDb().getDerivedConfiguration();
        var next = nextDb().getDerivedConfiguration();
        return new IndexingScriptChangeValidator(ClusterSpec.Id.from(cluster),
                                                 current.getSchema(), current.isStreaming(),
                                                 next.getSchema(), next.isStreaming(),
                                                 context());
    }

    protected Validation.ChangeContext context() {
        var deployState = new DeployState.Builder().build();
        return new Validation.Execution(null, deployState);
    }

    public void assertValidation() {
        List<VespaConfigChangeAction> action = validate();
        assertTrue(action.isEmpty());
    }

    public void assertValidation(VespaConfigChangeAction expected) {
        assertValidation(List.of(expected));
    }

    public void assertValidation(List<VespaConfigChangeAction> expected) {
        List<VespaConfigChangeAction> action = validate();
        assertEquals(expected, action);
    }

    public abstract List<VespaConfigChangeAction> validate();

}

