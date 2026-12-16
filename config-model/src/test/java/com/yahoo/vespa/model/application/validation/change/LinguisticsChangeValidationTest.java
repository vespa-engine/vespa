// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation.change;

import com.yahoo.component.Version;
import com.yahoo.config.application.api.ValidationId;
import com.yahoo.config.model.api.ConfigChangeAction;
import com.yahoo.config.model.api.ConfigChangeReindexAction;
import com.yahoo.config.provision.Environment;
import com.yahoo.config.provision.RegionName;
import com.yahoo.config.provision.SystemName;
import com.yahoo.config.provision.Zone;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.application.validation.ValidationTester;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests that changes to the linguistics components of the cluster indexing for a content cluster cause reindexing.
 *
 * @author bratseth
 */
public class LinguisticsChangeValidationTest {

    private static final Zone devZone = new Zone(SystemName.main, Environment.dev, RegionName.defaultName());

    private static final String lucene = component("lucene", "com.yahoo.language.lucene.LuceneLinguistics", "");
    private static final String luceneWithConfig = component("lucene", "com.yahoo.language.lucene.LuceneLinguistics",
                                                             luceneConfig("conf1"));
    private static final String luceneWithOtherConfig = component("lucene", "com.yahoo.language.lucene.LuceneLinguistics",
                                                                  luceneConfig("conf2"));
    private static final String openNlp = component("lucene", "com.yahoo.language.opennlp.OpenNlpLinguistics", "");
    private static final String provider = component("myProvider", "com.example.MyLinguisticsProvider", "");
    private static final String other = component("other", "com.example.MyComponent", "");
    private static final String otherWithConfig = component("other", "com.example.MyComponent", luceneConfig("conf1"));

    @Test
    void unchanged_linguistics_does_not_cause_reindexing() {
        var tester = new Tester();
        assertEquals(List.of(), tester.reindexActions(services(luceneWithConfig), services(luceneWithConfig)));
    }

    @Test
    void adding_linguistics_causes_reindexing() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: Removed nothing, " +
                             "added component com.yahoo.language.lucene.LuceneLinguistics: lucene"),
                     tester.reindexActions(services(""), services(lucene)));
    }

    @Test
    void removing_linguistics_causes_reindexing() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: " +
                             "Removed component com.yahoo.language.lucene.LuceneLinguistics: lucene, added nothing"),
                     tester.reindexActions(services(lucene), services("")));
    }

    @Test
    void changing_linguistics_class_causes_reindexing() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: " +
                             "Removed component com.yahoo.language.lucene.LuceneLinguistics: lucene, " +
                             "added component com.yahoo.language.opennlp.OpenNlpLinguistics: lucene"),
                     tester.reindexActions(services(lucene), services(openNlp)));
    }

    @Test
    void changing_linguistics_config_causes_reindexing() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: " +
                             "Removed component com.yahoo.language.lucene.LuceneLinguistics: lucene, " +
                             "language.lucene.lucene-analysis: {\"configDir\":\"conf1\"}, " +
                             "added component com.yahoo.language.lucene.LuceneLinguistics: lucene, " +
                             "language.lucene.lucene-analysis: {\"configDir\":\"conf2\"}"),
                     tester.reindexActions(services(luceneWithConfig), services(luceneWithOtherConfig)));
    }

    @Test
    void adding_linguistics_provider_causes_reindexing() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: Removed nothing, " +
                             "added component com.example.MyLinguisticsProvider: myProvider"),
                     tester.reindexActions(services(""), services(provider)));
    }

    @Test
    void unchanged_container_open_nlp_config_does_not_cause_reindexing() {
        var tester = new Tester();
        assertEquals(List.of(), tester.reindexActions(services(openNlpConfig(true)), services(openNlpConfig(true))));
    }

    @Test
    void adding_container_open_nlp_config_causes_reindexing() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: ai.vespa.opennlp.open-nlp in container " +
                             "cluster 'indexing' changed from nothing to {\"cjk\":\"true\"}"),
                     tester.reindexActions(services(""), services(openNlpConfig(true))));
    }

    @Test
    void changing_container_open_nlp_config_causes_reindexing() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: ai.vespa.opennlp.open-nlp in container " +
                             "cluster 'indexing' changed from {\"cjk\":\"true\"} to {\"cjk\":\"false\"}"),
                     tester.reindexActions(services(openNlpConfig(true)), services(openNlpConfig(false))));
    }

    @Test
    void changing_container_open_nlp_config_and_linguistics_is_reported_together() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: Removed nothing, " +
                             "added component com.yahoo.language.lucene.LuceneLinguistics: lucene; " +
                             "ai.vespa.opennlp.open-nlp in container cluster 'indexing' changed from nothing to {\"cjk\":\"true\"}"),
                     tester.reindexActions(services(""), services(lucene + openNlpConfig(true))));
    }

    @Test
    void changing_open_nlp_config_in_a_non_indexing_cluster_does_not_cause_reindexing() {
        var tester = new Tester();
        assertEquals(List.of(), tester.reindexActions(twoClusterServices(""), twoClusterServices(openNlpConfig(true))));
    }

    @Test
    void changing_linguistics_does_not_cause_reindexing_without_index_fields() {
        var tester = new Tester();
        tester.tester.setSchema("""
                                schema music {
                                  document music {
                                    field title type string {
                                      indexing: attribute | summary
                                    }
                                  }
                                }
                                """);
        assertEquals(List.of(), tester.reindexActions(services(""), services(lucene)));
    }

    @Test
    void changing_linguistics_does_not_cause_reindexing_with_only_tensor_index_fields() {
        var tester = new Tester();
        tester.tester.setSchema("""
                                schema music {
                                  document music {
                                    field title type string {
                                      indexing: attribute | summary
                                    }
                                    field embedding type tensor<float>(x[4]) {
                                      indexing: attribute | index
                                    }
                                  }
                                }
                                """);
        assertEquals(List.of(), tester.reindexActions(services(""), services(lucene)));
    }

    @Test
    void changing_linguistics_causes_reindexing_with_an_array_of_string_index() {
        var tester = new Tester();
        tester.tester.setSchema("""
                                schema music {
                                  document music {
                                    field tags type array<string> {
                                      indexing: index | summary
                                    }
                                  }
                                }
                                """);
        assertEquals(List.of("Document type 'music': Linguistics changed: Removed nothing, " +
                             "added component com.yahoo.language.lucene.LuceneLinguistics: lucene"),
                     tester.reindexActions(services(""), services(lucene)));
    }

    @Test
    void changing_linguistics_causes_reindexing_with_only_a_struct_field_index() {
        var tester = new Tester();
        tester.tester.setSchema("""
                                schema music {
                                  document music {
                                    struct person {
                                      field name type string {}
                                    }
                                    field artists type array<person> {
                                      indexing: summary
                                      struct-field name {
                                        indexing: index
                                      }
                                    }
                                  }
                                }
                                """);
        assertEquals(List.of("Document type 'music': Linguistics changed: Removed nothing, " +
                             "added component com.yahoo.language.lucene.LuceneLinguistics: lucene"),
                     tester.reindexActions(services(""), services(lucene)));
    }

    @Test
    void changing_other_components_does_not_cause_reindexing() {
        var tester = new Tester();
        assertEquals(List.of(), tester.reindexActions(services(lucene), services(lucene + other)));
        assertEquals(List.of(), tester.reindexActions(services(lucene + other), services(lucene + otherWithConfig)));
    }

    @Test
    void changing_linguistics_in_a_non_indexing_cluster_does_not_cause_reindexing() {
        var tester = new Tester();
        assertEquals(List.of(), tester.reindexActions(twoClusterServices(lucene), twoClusterServices(openNlp)));
    }

    @Test
    void changing_linguistics_in_the_indexing_cluster_of_two_causes_reindexing() {
        var tester = new Tester();
        assertEquals(List.of("Document type 'music': Linguistics changed: Removed nothing, " +
                             "added component com.yahoo.language.lucene.LuceneLinguistics: lucene"),
                     tester.reindexActions(twoClusterServices("", ""), twoClusterServices("", lucene)));
    }

    @Test
    void linguistics_change_without_version_change_requires_validation_override() {
        var tester = new Tester();
        assertEquals(List.of(Optional.of(ValidationId.indexingChange)),
                     tester.reindexValidationIds(services(""), new Version(8, 1, 0), services(lucene), new Version(8, 1, 0)));
    }

    @Test
    void linguistics_change_with_version_change_does_not_require_validation_override() {
        var tester = new Tester();
        assertEquals(List.of(Optional.empty()),
                     tester.reindexValidationIds(services(""), new Version(8, 1, 0), services(lucene), new Version(8, 2, 0)));
    }

    private static class Tester {

        private final ValidationTester tester = new ValidationTester();

        Tester() {
            tester.setSchema("""
                             schema music {
                               document music {
                                 field title type string {
                                   indexing: index | summary
                                 }
                               }
                             }
                             """);
        }

        /** Returns the messages of the reindex actions resulting from deploying next after previous. */
        List<String> reindexActions(String previousServices, String nextServices) {
            return reindexActions(previousServices, null, nextServices, null).stream()
                                                                            .map(ConfigChangeAction::getMessage)
                                                                            .toList();
        }

        /**
         * Returns the validation ids of the reindex actions resulting from deploying next after previous,
         * on the given Vespa versions.
         */
        List<Optional<ValidationId>> reindexValidationIds(String previousServices, Version previousVersion,
                                                          String nextServices, Version nextVersion) {
            return reindexActions(previousServices, previousVersion, nextServices, nextVersion).stream()
                                                                                               .map(ConfigChangeAction::validationId)
                                                                                               .toList();
        }

        private List<ConfigChangeAction> reindexActions(String previousServices, Version previousVersion,
                                                        String nextServices, Version nextVersion) {
            tester.setVespaVersion(previousVersion);
            VespaModel previous = tester.deploy(null, previousServices, devZone, "<validation-overrides />",
                                                "query", "indexing").getFirst();
            tester.setVespaVersion(nextVersion);
            List<ConfigChangeAction> actions = tester.deploy(previous, nextServices, devZone, "<validation-overrides />",
                                                             "query", "indexing").getSecond();
            return actions.stream()
                          .filter(action -> action instanceof ConfigChangeReindexAction)
                          .toList();
        }

    }

    private static String component(String id, String className, String config) {
        return "<component id='" + id + "' class='" + className + "' bundle='my-bundle'>" + config + "</component>";
    }

    private static String openNlpConfig(boolean cjk) {
        return "<config name='ai.vespa.opennlp.open-nlp'><cjk>" + cjk + "</cjk></config>";
    }

    private static String luceneConfig(String configDir) {
        return "<config name='language.lucene.lucene-analysis'><configDir>" + configDir + "</configDir></config>";
    }

    /** Returns services with a single container cluster, which is used for indexing, with the given components. */
    private static String services(String components) {
        return "<services version='1.0'>" +
               "  <container id='indexing' version='1.0'>" +
               "    <document-processing/>" +
               components +
               "    <nodes count='1'/>" +
               "  </container>" +
               "  <content id='default-content' version='1.0'>" +
               "    <redundancy>1</redundancy>" +
               "    <documents>" +
               "      <document type='music' mode='index'/>" +
               "      <document-processing cluster='indexing'/>" +
               "    </documents>" +
               "    <nodes count='1'/>" +
               "  </content>" +
               "</services>";
    }

    /** Returns services with a query cluster and the given non-indexing components, and the indexing cluster with lucene. */
    private static String twoClusterServices(String queryComponents) {
        return twoClusterServices(queryComponents, lucene);
    }

    private static String twoClusterServices(String queryComponents, String indexingComponents) {
        return "<services version='1.0'>" +
               "  <container id='query' version='1.0'>" +
               "    <search/>" +
               queryComponents +
               "    <nodes count='1'/>" +
               "  </container>" +
               "  <container id='indexing' version='1.0'>" +
               "    <document-processing/>" +
               indexingComponents +
               "    <nodes count='1'/>" +
               "  </container>" +
               "  <content id='default-content' version='1.0'>" +
               "    <redundancy>1</redundancy>" +
               "    <documents>" +
               "      <document type='music' mode='index'/>" +
               "      <document-processing cluster='indexing'/>" +
               "    </documents>" +
               "    <nodes count='1'/>" +
               "  </content>" +
               "</services>";
    }

}
