// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.derived;

import com.yahoo.document.config.DocumentmanagerConfig;
import com.yahoo.document.config.DocumenttypesConfig;
import com.yahoo.search.config.IndexInfoConfig;
import com.yahoo.search.config.SchemaInfoConfig;
import com.yahoo.search.query.profile.config.QueryProfilesConfig;
import com.yahoo.vespa.config.search.AttributesConfig;
import com.yahoo.vespa.config.search.ImportedFieldsConfig;
import com.yahoo.vespa.config.search.IndexschemaConfig;
import com.yahoo.vespa.config.search.RankProfilesConfig;
import com.yahoo.vespa.config.search.SummaryConfig;
import com.yahoo.vespa.config.search.core.OnnxModelsConfig;
import com.yahoo.vespa.config.search.core.RankingConstantsConfig;
import com.yahoo.vespa.config.search.summary.JuniperrcConfig;
import com.yahoo.vespa.config.search.vsm.VsmfieldsConfig;
import com.yahoo.vespa.config.search.vsm.VsmsummaryConfig;
import com.yahoo.vespa.configdefinition.IlscriptsConfig;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static java.util.Map.entry;

/**
 * Normalizes config files exported by tests (to config-model/temp/) into the form used
 * for expected files below config-model/src/test:
 * <ul>
 *     <li>array indexes are removed from keys, so <code>a[2].b</code> becomes <code>a[].b</code></li>
 *     <li>boolean values equal to the default given in the config definition are dropped</li>
 * </ul>
 * The config definition is the one embedded in the generated config class, found from the
 * name of the file. For files with no known config definition, only array indexes are removed.
 *
 * @author arnej
 */
public class ConfigFileNormalizer {

    /** Config definitions by config file name (without .cfg), as exported by derived tests */
    private static final Map<String, String[]> definitions = Map.ofEntries(
            entry("attributes", AttributesConfig.CONFIG_DEF_SCHEMA),
            entry("documentmanager", DocumentmanagerConfig.CONFIG_DEF_SCHEMA),
            entry("documenttypes", DocumenttypesConfig.CONFIG_DEF_SCHEMA),
            entry("ilscripts", IlscriptsConfig.CONFIG_DEF_SCHEMA),
            entry("imported-fields", ImportedFieldsConfig.CONFIG_DEF_SCHEMA),
            entry("index-info", IndexInfoConfig.CONFIG_DEF_SCHEMA),
            entry("indexschema", IndexschemaConfig.CONFIG_DEF_SCHEMA),
            entry("juniperrc", JuniperrcConfig.CONFIG_DEF_SCHEMA),
            entry("onnx-models", OnnxModelsConfig.CONFIG_DEF_SCHEMA),
            entry("query-profiles", QueryProfilesConfig.CONFIG_DEF_SCHEMA),
            entry("rank-profiles", RankProfilesConfig.CONFIG_DEF_SCHEMA),
            entry("ranking-constants", RankingConstantsConfig.CONFIG_DEF_SCHEMA),
            entry("schema-info", SchemaInfoConfig.CONFIG_DEF_SCHEMA),
            entry("summary", SummaryConfig.CONFIG_DEF_SCHEMA),
            entry("vsmfields", VsmfieldsConfig.CONFIG_DEF_SCHEMA),
            entry("vsmsummary", VsmsummaryConfig.CONFIG_DEF_SCHEMA));

    private static final Pattern mapKey = Pattern.compile("\\{(?:\"(?:[^\"\\\\]|\\\\.)*\"|[^\"}]*)}");

    private final Map<String, Boolean> booleanDefaults;

    /** Creates a normalizer for config files with the given name, e.g. "schema-info.cfg" */
    public static ConfigFileNormalizer forFile(String fileName) {
        String name = fileName.endsWith(".cfg") ? fileName.substring(0, fileName.length() - 4) : fileName;
        return new ConfigFileNormalizer(definitions.getOrDefault(name, new String[0]));
    }

    /** Creates a normalizer from the lines of a config definition */
    public ConfigFileNormalizer(String[] definition) {
        this.booleanDefaults = booleanDefaults(definition);
    }

    /** Returns the normalized content of the given config file */
    public static String normalize(Path file) {
        try {
            return forFile(file.getFileName().toString()).normalize(Files.readString(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Returns the given config file content normalized, ending with a newline unless empty */
    public String normalize(String content) {
        StringBuilder b = new StringBuilder();
        for (String line : content.split("\n")) {
            if (line.isBlank()) continue;
            String normalized = normalizeLine(line);
            if (normalized != null)
                b.append(normalized).append('\n');
        }
        return b.toString();
    }

    /** Returns the normalized line, or null if it should be dropped */
    private String normalizeLine(String line) {
        int space = keyEnd(line);
        String key = removeArrayIndexes(space < 0 ? line : line.substring(0, space));
        if (space < 0) return key;

        String value = line.substring(space + 1);
        Boolean defaultValue = booleanDefaults.get(mapKey.matcher(key).replaceAll("{}"));
        if (defaultValue != null && value.equals(defaultValue.toString())) return null;
        return key + " " + value;
    }

    /** Returns the position of the space ending the key, skipping spaces in quoted map keys, or -1 if none */
    private static int keyEnd(String line) {
        boolean inQuotes = false;
        boolean inMapKey = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '\\') i++;
                else if (c == '"') inQuotes = false;
            } else if (inMapKey) {
                if (c == '"') inQuotes = true;
                if (c == '}') inMapKey = false;
            } else {
                if (c == ' ') return i;
                if (c == '{') inMapKey = true;
            }
        }
        return -1;
    }

    /** Returns the given key with array indexes removed, leaving map keys (quoted or not) untouched */
    private static String removeArrayIndexes(String key) {
        StringBuilder b = new StringBuilder();
        boolean inQuotes = false;
        boolean inMapKey = false;
        boolean inIndex = false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (inQuotes) {
                b.append(c);
                if (c == '\\' && i + 1 < key.length())
                    b.append(key.charAt(++i));
                else if (c == '"')
                    inQuotes = false;
            } else if (inMapKey) {
                b.append(c);
                if (c == '"') inQuotes = true;
                if (c == '}') inMapKey = false;
            } else if (inIndex) {
                if (c == ']') {
                    b.append(c);
                    inIndex = false;
                }
            } else {
                b.append(c);
                if (c == '{') inMapKey = true;
                if (c == '[') inIndex = true;
            }
        }
        return b.toString();
    }

    /** Returns the default value of each boolean field which has one, by its key in the definition */
    private static Map<String, Boolean> booleanDefaults(String[] definition) {
        Map<String, Boolean> defaults = new HashMap<>();
        for (String line : definition) {
            int comment = line.indexOf('#');
            if (comment >= 0)
                line = line.substring(0, comment);
            List<String> tokens = List.of(line.trim().split("\\s+"));
            if (tokens.size() < 3 || ! tokens.get(1).equals("bool")) continue;
            for (String token : tokens.subList(2, tokens.size())) {
                if (token.startsWith("default="))
                    defaults.put(tokens.get(0), Boolean.parseBoolean(token.substring("default=".length())));
            }
        }
        return Map.copyOf(defaults);
    }

}
