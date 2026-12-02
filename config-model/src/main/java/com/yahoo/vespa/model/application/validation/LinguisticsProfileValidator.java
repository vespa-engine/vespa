// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation;

import com.yahoo.config.model.producer.UserConfigRepo;
import com.yahoo.schema.document.ImmutableSDField;
import com.yahoo.slime.Inspector;
import com.yahoo.vespa.config.ConfigDefinitionKey;
import com.yahoo.vespa.config.ConfigPayload;
import com.yahoo.vespa.model.application.validation.Validation.Context;

import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.logging.Level;

/**
 * Warns if a schema field refers to a linguistics profile which is not configured, in which case it has no effect.
 * Of the linguistics implementations in Vespa, only Lucene linguistics supports profiles, so when it is not
 * used, all profiles are reported (custom linguistics implementations may support profiles, but we cannot know).
 * Overly complicated due to configuration of Lucene linguistics is being done with config overrides.
 *
 * @author hmusum
 */
public class LinguisticsProfileValidator implements Validator {

    static final String LUCENE_LINGUISTICS_CLASS = "com.yahoo.language.lucene.LuceneLinguistics";
    static final String LUCENE_ANALYSIS_CONFIG_NAME = "lucene-analysis";

    @Override
    public void validate(Context context) {
        var configuredProfiles = configuredLuceneProfiles(context);

        // profile -> fields referring to it
        Map<String, Set<String>> missing = new TreeMap<>();
        for (var cluster : context.model().getSearchClusters()) {
            for (var schemaInfo : cluster.schemas().values()) {
                var schema = schemaInfo.fullSchema();
                for (var field : schema.allConcreteFields())
                    collectMissing(schema.getName(), field, configuredProfiles.orElse(Set.of()), missing);
            }
        }

        String reason = configuredProfiles.isPresent()
                        ? " is not configured in the " + LUCENE_ANALYSIS_CONFIG_NAME + " config of Lucene linguistics, " +
                          "default analyzers will be used instead"
                        : " has no effect: Lucene linguistics is not configured, and the default linguistics " +
                          "implementation does not support profiles";
        missing.forEach((profile, fields) ->
            context.deployState().getDeployLogger().logApplicationPackage(
                    Level.WARNING,
                    "Linguistics profile '" + profile + "' used by " + String.join(", ", fields) + reason));
    }

    private static void collectMissing(String schemaName, ImmutableSDField field, Set<String> configuredProfiles,
                                       Map<String, Set<String>> missing) {
        for (var profile : new String[] { field.getIndexLinguisticsProfile(), field.getSearchLinguisticsProfile() }) {
            if (profile != null && ! configuredProfiles.contains(profile))
                missing.computeIfAbsent(profile, __ -> new TreeSet<>())
                       .add("field '" + field.getName() + "' in schema '" + schemaName + "'");
        }
        for (var structField : field.getStructFields())
            collectMissing(schemaName, structField, configuredProfiles, missing);
    }

    /**
     * Returns the profiles configured for Lucene linguistics in any container cluster,
     * or empty if Lucene linguistics is not used.
     */
    private static Optional<Set<String>> configuredLuceneProfiles(Context context) {
        boolean luceneInUse = false;
        Set<String> profiles = new HashSet<>();
        for (var cluster : context.model().getContainerClusters().values()) {
            luceneInUse |= addProfiles(cluster.getUserConfigs(), profiles);
            for (var component : cluster.getAllComponents()) {
                luceneInUse |= LUCENE_LINGUISTICS_CLASS.equals(component.getClassId().getName());
                luceneInUse |= addProfiles(component.getUserConfigs(), profiles);
            }
        }
        return luceneInUse ? Optional.of(profiles) : Optional.empty();
    }

    /** Adds profiles found in Lucene analysis config, if any. Returns whether such config was found. */
    private static boolean addProfiles(UserConfigRepo userConfigs, Set<String> profiles) {
        boolean found = false;
        for (ConfigDefinitionKey key : userConfigs.configsProduced()) {
            if ( ! LUCENE_ANALYSIS_CONFIG_NAME.equals(key.getName())) continue;
            found = true;
            Inspector analysis = ConfigPayload.fromBuilder(userConfigs.get(key)).getSlime().get().field("analysis");
            analysis.traverse((String analyzerKey, Inspector __) -> profileOf(analyzerKey).ifPresent(profiles::add));
        }
        return found;
    }

    /** Returns the profile of an analyzer key on the form 'profile=p;language=l;stemMode=s', if any. Parsed as in AnalyzerKey. */
    static Optional<String> profileOf(String analyzerKey) {
        for (var part : analyzerKey.split(";")) {
            var keyValue = part.trim().split("=");
            if (keyValue.length == 2 && keyValue[0].equals("profile"))
                return Optional.of(keyValue[1]);
        }
        return Optional.empty();
    }

}
