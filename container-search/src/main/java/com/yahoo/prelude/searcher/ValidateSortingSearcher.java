// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.prelude.searcher;

import com.yahoo.component.chain.dependencies.After;
import com.yahoo.component.chain.dependencies.Before;
import com.yahoo.prelude.fastsearch.DocumentdbInfoConfig;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.search.Searcher;
import com.yahoo.search.config.ClusterConfig;
import com.yahoo.search.query.Sorting;
import com.yahoo.search.result.ErrorMessage;
import com.yahoo.search.schema.Field;
import com.yahoo.search.schema.RankProfile;
import com.yahoo.search.schema.Schema;
import com.yahoo.search.schema.SchemaInfo;
import com.yahoo.search.searchchain.Execution;
import com.yahoo.search.searchchain.PhaseNames;
import com.yahoo.vespa.config.search.AttributesConfig;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.yahoo.prelude.querytransform.NormalizingSearcher.ACCENT_REMOVAL;

/**
 * Check sorting specification makes sense to the search cluster before
 * passing it on to the backend.
 *
 * @author Steinar Knutsen
 */
@Before(PhaseNames.BACKEND)
@After(ACCENT_REMOVAL)
public class ValidateSortingSearcher extends Searcher {

    // TODO: Move attribute-sort metadata and validation to SchemaInfo,
    // including validation of streaming schemas.
    private final boolean isStreaming;

    private Map<String, AttributesConfig.Attribute> attributeNames = null;
    private Set<String> importedAttributeNames = Set.of();
    private String clusterName = "";
    private final Map<String, DocumentdbInfoConfig.Documentdb.Mode.Enum> schemaModes;

    public ValidateSortingSearcher(ClusterConfig clusterConfig,
                                   AttributesConfig attributesConfig,
                                   DocumentdbInfoConfig documentdbInfoConfig) {
        initAttributeNames(attributesConfig);
        setClusterName(clusterConfig.clusterName());
        isStreaming = clusterConfig.indexMode() == ClusterConfig.IndexMode.Enum.STREAMING;
        schemaModes = schemaModesFrom(documentdbInfoConfig);
    }

    private static Map<String, DocumentdbInfoConfig.Documentdb.Mode.Enum> schemaModesFrom(DocumentdbInfoConfig config) {
        Map<String, DocumentdbInfoConfig.Documentdb.Mode.Enum> modes = new LinkedHashMap<>();
        for (DocumentdbInfoConfig.Documentdb docDb : config.documentdb()) {
            if (docDb.mode() == DocumentdbInfoConfig.Documentdb.Mode.Enum.STORE_ONLY)
                continue;
            modes.put(docDb.name(), docDb.mode());
        }
        return Map.copyOf(modes);
    }

    @Override
    public Result search(Query query, Execution execution) {
        ErrorMessage error = validate(query, execution.context().schemaInfo());
        if (error != null)
            return new Result(query, error);
        return execution.search(query);
    }

    public String getClusterName() { return clusterName; }

    public void setClusterName(String clusterName) { this.clusterName = clusterName; }

    private Map<String, AttributesConfig.Attribute> getAttributeNames() { return attributeNames; }

    public void setAttributeNames(Map<String, AttributesConfig.Attribute> attributeNames) {
        this.attributeNames = attributeNames;
    }

    public void initAttributeNames(AttributesConfig config) {
        HashMap<String, AttributesConfig.Attribute> attributes = new HashMap<>(config.attribute().size());

        for (AttributesConfig.Attribute attr : config.attribute()) {
            attributes.put(attr.name(), attr);
        }
        setAttributeNames(attributes);
        // Kept separately because a regular attribute in another schema may have the same name
        importedAttributeNames = config.attribute().stream()
                                       .filter(AttributesConfig.Attribute::imported)
                                       .map(AttributesConfig.Attribute::name)
                                       .collect(Collectors.toUnmodifiableSet());
    }

    private ErrorMessage validate(Query query, SchemaInfo schemaInfo) {
        Sorting sorting = query.getRanking().getSorting();
        List<Sorting.FieldOrder> l = (sorting != null) ? sorting.fieldOrders() : null;

        if (l == null) {
            return null;
        }
        Map<String, AttributesConfig.Attribute> names = getAttributeNames();
        if (names == null) {
            return null;
        }

        String queryLocale = null;
        if (query.getModel().getLocale() != null) {
            queryLocale = query.getModel().getLocale().toString();
        }

        for (Sorting.FieldOrder f : l) {
            if (f.getSorter() instanceof Sorting.FeatureSorter) {
                ErrorMessage featureError = validateFeatureSort(query, schemaInfo, f.getFieldName());
                if (featureError != null)
                    return featureError;
                continue;
            }
            String name = f.getFieldName();
            String mapKey = f.getSorter().getMapKey();
            if (mapKey != null) {
                ErrorMessage mapError = validateMapSort(query, schemaInfo, name);
                if (mapError != null)
                    return mapError;
            }
            String attributeName = mapKey == null ? name : name + ".value";
            if ("[rank]".equals(name) || "[docid]".equals(name)) {
                // built-in constants
            } else if ("[relevance]".equals(name) || "[relevancy]".equals(name)) { // aliases
                f.getSorter().setName("[rank]");
            } else if (names.containsKey(attributeName)) {
                AttributesConfig.Attribute attrConfig = names.get(attributeName);
                if (attrConfig == null)
                    return ErrorMessage.createInvalidQueryParameter("Cluster '" + getClusterName() +
                                                                    "' has no attribute config for field '" + name + "'");
                if (f.getSortOrder() == Sorting.Order.UNDEFINED) {
                    f.setAscending(attrConfig.sortascending());
                }
                if (f.getSorter().getClass().equals(Sorting.AttributeSorter.class)) {
                    // This indicates that it shall use default.
                    if ((attrConfig.datatype() == AttributesConfig.Attribute.Datatype.STRING)) {
                        Sorting.AttributeSorter defaultSorter;
                        if (attrConfig.sortfunction() == AttributesConfig.Attribute.Sortfunction.UCA) {
                            String locale = attrConfig.sortlocale();
                            if (locale == null || locale.isEmpty()) {
                                locale = queryLocale;
                            }
                            // can only use UcaSorter if we have knowledge about wanted locale
                            if (locale != null) {
                                defaultSorter = new Sorting.UcaSorter(name, locale, Sorting.UcaSorter.Strength.UNDEFINED);
                            } else {
                                // wanted UCA but no locale known, so use lowercase as fallback
                                defaultSorter = new Sorting.LowerCaseSorter(name);
                            }
                        } else if (attrConfig.sortfunction() == AttributesConfig.Attribute.Sortfunction.LOWERCASE) {
                            defaultSorter = new Sorting.LowerCaseSorter(name);
                        } else if (attrConfig.sortfunction() == AttributesConfig.Attribute.Sortfunction.RAW) {
                            defaultSorter = new Sorting.RawSorter(name);
                        } else {
                            // default if no config found for this string attribute
                            defaultSorter = new Sorting.LowerCaseSorter(name);
                        }
                        // Set the key first: Other clusters searched concurrently share this field order
                        defaultSorter.setMapKey(mapKey);
                        f.setSorter(defaultSorter);
                    }
                    else if (attrConfig.datatype() == AttributesConfig.Attribute.Datatype.TENSOR) {
                        throw new IllegalArgumentException("Cannot sort on field '" + attrConfig.name() +
                                                           "' because it is a tensor");
                    }

                }
                if (f.getSorter() instanceof Sorting.UcaSorter sorter) {
                    String locale = sorter.getLocale();

                    if (locale == null || locale.isEmpty()) {
                        // first fallback
                        locale = attrConfig.sortlocale();
                    }
                    if (locale == null || locale.isEmpty()) {
                        // second fallback
                        locale = queryLocale;
                    }
                    // final fallback
                    if (locale == null || locale.isEmpty()) {
                        locale = "en_US";
                    }

                    Sorting.UcaSorter.Strength strength = sorter.getStrength();
                    if (sorter.getStrength() == Sorting.UcaSorter.Strength.UNDEFINED) {
                        strength = config2Strength(attrConfig.sortstrength());
                    }
                    if ((sorter.getStrength() == Sorting.UcaSorter.Strength.UNDEFINED) || (sorter.getLocale() == null) || sorter.getLocale().isEmpty()) {
                        sorter.setLocale(locale, strength);
                    }
                }
            } else {
                if (isStreaming)
                    continue;
                return ErrorMessage.createInvalidQueryParameter("Cluster '" + getClusterName() +
                                                                "' has no sortable attribute named '" + name + "'");
            }
        }
        return null;
    }

    private ErrorMessage validateFeatureSort(Query query, SchemaInfo schemaInfo, String featureName) {
        String profileName = query.getRanking().getProfile();
        for (Schema schema : schemaInfo.newSession(query).schemas()) {
            var mode = schemaModes.get(schema.name());
            if (mode == null)
                continue;
            if (mode != DocumentdbInfoConfig.Documentdb.Mode.Enum.INDEX) {
                return ErrorMessage.createInvalidQueryParameter(
                        "Cluster '" + getClusterName() + "' cannot sort by feature(" + featureName +
                        ") because schema '" + schema.name() + "' is not indexed");
            }
            RankProfile profile = schema.rankProfiles().get(profileName);
            if (profile == null || ! profile.sortFeatures().contains(featureName)) {
                return ErrorMessage.createInvalidQueryParameter(
                        "Cluster '" + getClusterName() + "' cannot sort by feature(" + featureName +
                        "): rank profile '" + profileName + "' in schema '" + schema.name() +
                        "' does not allow it");
            }
        }
        return null;
    }

    /**
     * Content nodes only log an issue and return unsorted hits when they cannot sort by a map entry,
     * so everything they don't support must be rejected here.
     */
    private ErrorMessage validateMapSort(Query query, SchemaInfo schemaInfo, String name) {
        String keyName = name + ".key";
        String valueName = name + ".value";
        Field.Type valueType = null;
        for (Schema schema : targetedSchemas(query, schemaInfo)) {
            String inSchema = " in schema '" + schema.name() + "'";
            if (schemaModes.get(schema.name()) != DocumentdbInfoConfig.Documentdb.Mode.Enum.INDEX)
                return mapSortError(name, "schema '" + schema.name() + "' is not indexed");
            Field field = schema.fields().get(name);
            if (field == null || ! (field.type() instanceof Field.MapFieldType mapType)
                || mapType.keyType().kind() != Field.Type.Kind.STRING)
                return mapSortError(name, "'" + name + "' is not a map with string keys" + inSchema);
            if ( ! isSortableMapValue(mapType.valueType()))
                return mapSortError(name, "sorting by map values of type " + mapType.valueType().kind() +
                                          " is not supported" + inSchema);
            if ( ! isAttribute(keyName, schema) || ! isAttribute(valueName, schema))
                return mapSortError(name, "both the key and the value must be attributes" + inSchema +
                                          ". Add 'struct-field key { indexing: attribute }' and" +
                                          " 'struct-field value { indexing: attribute }' to the field");
            if (valueType != null && ! valueType.equals(mapType.valueType()))
                return mapSortError(name, "the map value type" + inSchema + " is different from other schemas." +
                                          " Use 'restrict' to search schemas with the same type");
            valueType = mapType.valueType();
        }
        if (importedAttributeNames.contains(keyName) || importedAttributeNames.contains(valueName))
            return mapSortError(name, "'" + name + "' is imported by a schema in this cluster");
        if ( ! isArrayAttribute(keyName) || ! isArrayAttribute(valueName))
            return mapSortError(name, "'" + keyName + "' and '" + valueName + "' are not both attributes in this cluster");
        return null;
    }

    private List<Schema> targetedSchemas(Query query, SchemaInfo schemaInfo) {
        List<Schema> schemas = schemaInfo.newSession(query).schemas().stream()
                                         .filter(schema -> schemaModes.containsKey(schema.name()))
                                         .toList();
        if ( ! schemas.isEmpty()) return schemas;
        // Schema info does not know the source if it is the name of a search chain, so use all schemas in this cluster
        Set<String> restrict = query.getModel().getRestrict();
        return schemaInfo.schemas().values().stream()
                         .filter(schema -> schemaModes.containsKey(schema.name()))
                         .filter(schema -> restrict.isEmpty() || restrict.contains(schema.name()))
                         .toList();
    }

    private ErrorMessage mapSortError(String name, String reason) {
        return ErrorMessage.createInvalidQueryParameter("Cluster '" + getClusterName() + "' cannot sort by a map key in '" +
                                                        name + "': " + reason);
    }

    private static boolean isSortableMapValue(Field.Type type) {
        return switch (type.kind()) {
            case BYTE, INT, LONG, FLOAT, DOUBLE, STRING -> true;
            default -> false;
        };
    }

    private static boolean isAttribute(String fieldName, Schema schema) {
        Field field = schema.fields().get(fieldName);
        return field != null && field.isAttribute();
    }

    private boolean isArrayAttribute(String name) {
        AttributesConfig.Attribute attribute = getAttributeNames().get(name);
        return attribute != null && attribute.collectiontype() == AttributesConfig.Attribute.Collectiontype.ARRAY;
    }

    private static Sorting.UcaSorter.Strength config2Strength(AttributesConfig.Attribute.Sortstrength.Enum s) {
        if (s == AttributesConfig.Attribute.Sortstrength.PRIMARY) {
            return Sorting.UcaSorter.Strength.PRIMARY;
        } else if (s == AttributesConfig.Attribute.Sortstrength.SECONDARY) {
            return Sorting.UcaSorter.Strength.SECONDARY;
        } else if (s == AttributesConfig.Attribute.Sortstrength.TERTIARY) {
            return Sorting.UcaSorter.Strength.TERTIARY;
        } else if (s == AttributesConfig.Attribute.Sortstrength.QUATERNARY) {
            return Sorting.UcaSorter.Strength.QUATERNARY;
        } else if (s == AttributesConfig.Attribute.Sortstrength.IDENTICAL) {
            return Sorting.UcaSorter.Strength.IDENTICAL;
        }
        return Sorting.UcaSorter.Strength.PRIMARY;
    }

}
