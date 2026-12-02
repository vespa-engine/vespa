// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation;

import com.yahoo.config.model.NullConfigModelRegistry;
import com.yahoo.config.model.deploy.TestDeployState;
import com.yahoo.config.model.deploy.TestProperties;
import com.yahoo.config.model.test.MockApplicationPackage;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.test.utils.DeployLoggerStub;
import org.junit.jupiter.api.Test;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;

import static com.yahoo.config.model.test.TestUtil.joinLines;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author hmusum
 */
class LinguisticsProfileValidatorTest {

    private static final String LUCENE_LINGUISTICS = joinLines(
            "<component id='com.yahoo.language.lucene.LuceneLinguistics' bundle='lucene-linguistics'>",
            "  <config name='com.yahoo.language.lucene.lucene-analysis'>",
            "    <analysis>",
            "      <item key='profile=configured;language=en'>",
            "        <tokenizer><name>standard</name></tokenizer>",
            "      </item>",
            "      <item key='en'>",
            "        <tokenizer><name>standard</name></tokenizer>",
            "      </item>",
            "    </analysis>",
            "  </config>",
            "</component>");

    @Test
    void warnsForMissingProfile() throws IOException, SAXException {
        assertEquals(List.of(new DeployLoggerStub.LogEntry(
                             Level.WARNING,
                             "Linguistics profile 'missing' used by field 'keywords' in schema 'test' is not configured " +
                             "in the lucene-analysis config of Lucene linguistics, default analyzers will be used instead")),
                     warnings(LUCENE_LINGUISTICS, "missing", "configured"));
    }

    @Test
    void noWarningForConfiguredProfiles() throws IOException, SAXException {
        assertEquals(List.of(), warnings(LUCENE_LINGUISTICS, "configured", "configured"));
    }

    @Test
    void warnsForAnyProfileWithoutLuceneLinguistics() throws IOException, SAXException {
        assertEquals(List.of(new DeployLoggerStub.LogEntry(
                             Level.WARNING,
                             "Linguistics profile 'p1' used by field 'keywords' in schema 'test' has no effect: " +
                             "Lucene linguistics is not configured, and the default linguistics implementation " +
                             "does not support profiles")),
                     warnings("", "p1", "p1"));
    }

    @Test
    void noWarningWithoutProfiles() throws IOException, SAXException {
        assertEquals(List.of(), warnings("", null, null));
    }

    @Test
    void profileIsParsedFromAnalyzerKey() {
        assertEquals(Optional.of("p1"), LinguisticsProfileValidator.profileOf("profile=p1"));
        assertEquals(Optional.of("p1"), LinguisticsProfileValidator.profileOf("language=en; profile=p1;stemMode=NONE"));
        assertEquals(Optional.empty(), LinguisticsProfileValidator.profileOf("language=en"));
        assertEquals(Optional.empty(), LinguisticsProfileValidator.profileOf("en/BEST"));
    }

    private static List<DeployLoggerStub.LogEntry> warnings(String components, String indexProfile, String searchProfile)
            throws IOException, SAXException {
        var services = joinLines("<services version='1.0'>",
                                 "  <container version='1.0'>",
                                 components,
                                 "    <search/>",
                                 "    <document-processing/>",
                                 "  </container>",
                                 "  <content id='content' version='1.0'>",
                                 "    <redundancy>1</redundancy>",
                                 "    <documents><document type='test' mode='index'/></documents>",
                                 "  </content>",
                                 "</services>");
        var schema = joinLines("schema test {",
                               "  document test {",
                               "    field keywords type string {",
                               "      indexing: index | summary",
                               indexProfile == null ? "" : joinLines(
                               "      linguistics {",
                               "        profile {",
                               "          index: " + indexProfile,
                               "          search: " + searchProfile,
                               "        }",
                               "      }"),
                               "    }",
                               "  }",
                               "}");
        var logger = new DeployLoggerStub();
        var state = TestDeployState.createBuilder()
                                   .applicationPackage(new MockApplicationPackage.Builder()
                                                               .withServices(services)
                                                               .withSchemas(List.of(schema))
                                                               .build())
                                   .properties(new TestProperties())
                                   .deployLogger(logger)
                                   .build();
        new LinguisticsProfileValidator().validate(Validation.createContext(new VespaModel(new NullConfigModelRegistry(), state), state));
        return logger.entries.stream().filter(entry -> entry.message.contains("Linguistics profile")).toList();
    }

}
