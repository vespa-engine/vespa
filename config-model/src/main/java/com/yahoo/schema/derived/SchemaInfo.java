// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.derived;

import com.yahoo.document.ArrayDataType;
import com.yahoo.document.DataType;
import com.yahoo.document.MapDataType;
import com.yahoo.document.PrimitiveDataType;
import com.yahoo.document.ReferenceDataType;
import com.yahoo.document.StructuredDataType;
import com.yahoo.document.TensorDataType;
import com.yahoo.document.WeightedSetDataType;
import com.yahoo.document.annotation.AnnotationReferenceDataType;
import com.yahoo.documentmodel.NewDocumentReferenceDataType;
import com.yahoo.schema.document.Attribute;
import com.yahoo.schema.document.ComplexIndexFieldUtils;
import com.yahoo.schema.document.FieldSet;
import com.yahoo.schema.document.GeoPos;
import com.yahoo.schema.document.ImmutableSDField;
import com.yahoo.search.config.SchemaInfoConfig;
import com.yahoo.schema.Index;
import com.yahoo.schema.RankProfile;
import com.yahoo.schema.RankProfileRegistry;
import com.yahoo.schema.Schema;
import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.vespa.indexinglanguage.ExpressionVisitor;
import com.yahoo.vespa.indexinglanguage.expressions.EmbedExpression;
import com.yahoo.vespa.indexinglanguage.expressions.Expression;
import com.yahoo.vespa.indexinglanguage.expressions.OutputExpression;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Information about a schema.
 *
 * @author bratseth
 */
@SuppressWarnings("removal")
public final class SchemaInfo extends Derived {

    private final Schema schema;

    // Info about profiles needed in memory after build.
    // The rank profile registry itself is not kept around due to its size.
    private final Map<String, RankProfileInfo> rankProfiles;

    private final Summaries summaries;
    private final IndexMode indexMode;

    public enum IndexMode {

        INDEX("index"), STREAMING("streaming"), STORE_ONLY("store-only");

        private final String xmlValue;

        IndexMode(String xmlValue) { this.xmlValue = xmlValue; }

        public String xmlValue() { return xmlValue; }

    }

    public SchemaInfo(Schema schema, String indexMode, RankProfileRegistry rankProfileRegistry, Summaries summaries) {
        this(schema, indexMode(indexMode), rankProfileRegistry, summaries);
    }
    public SchemaInfo(Schema schema, IndexMode indexMode, RankProfileRegistry rankProfileRegistry, Summaries summaries) {
        this.schema = schema;
        this.rankProfiles = Collections.unmodifiableMap(toRankProfiles(rankProfileRegistry.rankProfilesOf(schema)));
        this.summaries = summaries;
        this.indexMode = indexMode;
    }

    private static IndexMode indexMode(String mode) {
        if (mode == null) return IndexMode.INDEX;
        return switch (mode) {
            case "index" -> IndexMode.INDEX;
            case "streaming" -> IndexMode.STREAMING;
            case "store-only" -> IndexMode.STORE_ONLY;
            default -> IndexMode.STORE_ONLY;
        };
    }

    public IndexMode getIndexMode() { return indexMode; }

    public String name() { return schema.getName(); }

    @Override
    public String getDerivedName() { return "schema-info"; }

    public Schema fullSchema() { return schema; }

    public Map<String, RankProfileInfo> rankProfiles() { return rankProfiles; }

    private Map<String, RankProfileInfo> toRankProfiles(Collection<RankProfile> rankProfiles) {
        Map<String, RankProfileInfo> rankProfileInfos = new LinkedHashMap<>();
        rankProfiles.forEach(profile -> rankProfileInfos.put(profile.name(), new RankProfileInfo(profile)));
        return rankProfileInfos;
    }

    public void getConfig(SchemaInfoConfig.Builder builder) {
        var schemaBuilder = new SchemaInfoConfig.Schema.Builder();
        schemaBuilder.name(schema.getName());
        schema.getExplanation().ifPresent(schemaBuilder::explanation);
        addFieldsConfig(schemaBuilder);
        addFieldSetConfig(schemaBuilder);
        addSummaryConfig(schemaBuilder);
        addRankProfilesConfig(schemaBuilder);
        builder.schema(schemaBuilder);
    }

    public void export(String toDirectory) throws IOException {
        var builder = new SchemaInfoConfig.Builder();
        getConfig(builder);
        export(toDirectory, builder.build());
    }

    private void addFieldsConfig(SchemaInfoConfig.Schema.Builder schemaBuilder) {
        // Extra fields which are attributes are also added to the document type, so they are listed twice
        Set<String> added = new HashSet<>();
        Map<String, String> inputExpressions = inputExpressions();
        for (var field : schema.allFieldsList()) {
            if ( ! added.add(field.getName())) continue;
            addFieldConfig(field, field.doesAttributing(), Optional.ofNullable(inputExpressions.get(field.getName())), schemaBuilder);
            addStructFieldsConfig(field, added, schemaBuilder);
            if (field.isImportedField()) continue;
            for (var index : field.getIndices().values()) {
                if ( ! index.getName().equals(field.getName())) // additional index
                    addFieldConfig(index, field, schemaBuilder);
            }
            for (var attribute : field.getAttributes().values()) {
                if ( ! attribute.getName().equals(field.getName())) // additional attribute
                    addFieldConfig(attribute, field, schemaBuilder);
            }
        }
    }

    /**
     * Returns the expression to use in queries to produce an input to match against each field which receives
     * the output of an embed expression, e.g. "embed(myEmbedder, @input)".
     * If a field receives output from multiple embed expressions, the first one is used.
     */
    private Map<String, String> inputExpressions() {
        Map<String, String> inputExpressions = new HashMap<>();
        for (var field : schema.allFieldsList()) {
        if (field.isImportedField()) continue;
            var visitor = new EmbedderVisitor();
            visitor.visit(field.getIndexingScript());
            if (visitor.inputExpression == null) continue;
            for (var outputField : visitor.outputFields)
                inputExpressions.putIfAbsent(outputField, visitor.inputExpression);
        }
        return inputExpressions;
    }

    /** Adds the struct fields of the given field, recursively, by their full name, e.g. "myStruct.myField". */
    private void addStructFieldsConfig(ImmutableSDField field, Set<String> added, SchemaInfoConfig.Schema.Builder schemaBuilder) {
        if ( ! field.usesStructOrMap()) return;
        if (GeoPos.isAnyPos(field.getDataType())) return;
        for (var structField : field.getStructFields()) {
            if ( ! added.add(structField.getName())) continue;
            // Struct fields may have attributes without doing attributing themselves, if their parent field has indexing
            addFieldConfig(structField, structField.getAttributes().containsKey(structField.getName()), Optional.empty(), schemaBuilder);
            addStructFieldsConfig(structField, added, schemaBuilder);
        }
    }

    /** Returns whether the field is indexed, including struct field indexes in indexed mode, as in IndexInfo. */
    private boolean doesIndexing(ImmutableSDField field) {
        return indexMode == IndexMode.STREAMING ? field.doesIndexing() : ComplexIndexFieldUtils.doesIndexing(field, schema);
    }

    private void addFieldConfig(ImmutableSDField field, boolean isAttribute, Optional<String> inputExpression,
                                SchemaInfoConfig.Schema.Builder schemaBuilder) {
        var fieldBuilder = new SchemaInfoConfig.Schema.Field.Builder();
        fieldBuilder.name(field.getName());
        fieldBuilder.type(toTypeSpec(field.getDataType()));
        for (var alias : field.getAliasToName().entrySet()) {
            if (alias.getValue().equals(field.getName()))
                fieldBuilder.alias(alias.getKey());
        }
        boolean isIndex = doesIndexing(field);
        fieldBuilder.attribute(isAttribute);
        fieldBuilder.index(isIndex);
        fieldBuilder.matchType(toMatchType(field, isAttribute || isIndex));
        field.getExplanation().ifPresent(fieldBuilder::explanation);
        inputExpression.ifPresent(fieldBuilder::inputExpression);
        addPredicateBounds(field.getAttributes().get(field.getName()), fieldBuilder);
        // An imported field reports the fast map searches of its parent field, but has no lookup attribute
        if ( ! field.isImportedField()) {
            for (var fastMapFields : field.getFastMapSearches()) {
                fieldBuilder.fastMapSearchFields(new SchemaInfoConfig.Schema.Field.FastMapSearchFields.Builder()
                                                         .lookupName(fastMapFields.lookupName())
                                                         .keyField(fastMapFields.keyField())
                                                         .keyType(toTypeSpec(fastMapFields.keyType()))
                                                         .valueField(fastMapFields.valueField())
                                                         .valueType(toTypeSpec(fastMapFields.valueType())));
            }
        }
        schemaBuilder.field(fieldBuilder);
    }

    // TODO: Make fields and indexes 1-1 so that this can be removed
    private void addFieldConfig(Index index, ImmutableSDField field, SchemaInfoConfig.Schema.Builder schemaBuilder) {
        var fieldBuilder = new SchemaInfoConfig.Schema.Field.Builder();
        fieldBuilder.name(index.getName());
        fieldBuilder.type(toTypeSpec(field.getDataType()));
        for (Iterator<String> i = index.aliasIterator(); i.hasNext(); )
            fieldBuilder.alias(i.next());
        fieldBuilder.attribute(false);
        fieldBuilder.index(true);
        fieldBuilder.matchType(toMatchType(field, true));
        schemaBuilder.field(fieldBuilder);
    }

    // TODO: Make fields and attributes 1-1 so that this can be removed
    private void addFieldConfig(Attribute attribute, ImmutableSDField field, SchemaInfoConfig.Schema.Builder schemaBuilder) {
        var fieldBuilder = new SchemaInfoConfig.Schema.Field.Builder();
        fieldBuilder.name(attribute.getName());
        fieldBuilder.type(toTypeSpec(field.getDataType()));
        for (var alias : attribute.getAliases())
            fieldBuilder.alias(alias);
        fieldBuilder.attribute(true);
        fieldBuilder.index(false);
        fieldBuilder.matchType(toMatchType(field, true));
        addPredicateBounds(attribute, fieldBuilder);
        schemaBuilder.field(fieldBuilder);
    }

    /** Sets the bounds of a predicate attribute, which are the full long range unless set in the schema. */
    private void addPredicateBounds(Attribute attribute, SchemaInfoConfig.Schema.Field.Builder fieldBuilder) {
        if (attribute == null || attribute.getType() != Attribute.Type.PREDICATE) {
            return;
        }
        fieldBuilder.predicateLowerBound(attribute.lowerBound());
        fieldBuilder.predicateUpperBound(attribute.upperBound());
    }

    private SchemaInfoConfig.Schema.Field.MatchType.Enum toMatchType(ImmutableSDField field, boolean searchable) {
        if (!searchable)
            return SchemaInfoConfig.Schema.Field.MatchType.NONE;
        if (field.getDataType().getPrimitiveType() != PrimitiveDataType.STRING)
            return SchemaInfoConfig.Schema.Field.MatchType.NONE;
        return switch (field.getMatching().getType()) {
            case TEXT -> SchemaInfoConfig.Schema.Field.MatchType.TEXT;
            case WORD -> SchemaInfoConfig.Schema.Field.MatchType.WORD;
            case EXACT -> SchemaInfoConfig.Schema.Field.MatchType.EXACT;
            case GRAM -> SchemaInfoConfig.Schema.Field.MatchType.GRAM;
        };
    }

    private void addFieldSetConfig(SchemaInfoConfig.Schema.Builder schemaBuilder) {
        for (var fieldSet : schema.fieldSets().builtInFieldSets().values())
            addFieldSetConfig(fieldSet, schemaBuilder);
        for (var fieldSet : schema.fieldSets().userFieldSets().values())
            addFieldSetConfig(fieldSet, schemaBuilder);
    }

    private void addFieldSetConfig(FieldSet fieldSet, SchemaInfoConfig.Schema.Builder schemaBuilder) {
        var fieldSetBuilder = new SchemaInfoConfig.Schema.Fieldset.Builder();
        fieldSetBuilder.name(fieldSet.getName());
        for (String fieldName : fieldSet.getFieldNames())
            fieldSetBuilder.field(fieldName);
        schemaBuilder.fieldset(fieldSetBuilder);
    }

    private void addSummaryConfig(SchemaInfoConfig.Schema.Builder schemaBuilder) {
        for (var summary : summaries.asList()) {
            var summaryBuilder = new SchemaInfoConfig.Schema.Summaryclass.Builder();
            summaryBuilder.name(summary.getName());
            for (var field : summary.fields().values()) {
                var fieldsBuilder = new SchemaInfoConfig.Schema.Summaryclass.Fields.Builder();
                fieldsBuilder.name(field.getName())
                             .type(field.getType().getName())
                             .dynamic(SummaryClass.commandRequiringQuery(field.getCommand()) ||
                                      SummaryClass.elementsSelectorRequiringQuery(field.getElementsSelector()))
                             .highlight(field.isHighlight());
                summaryBuilder.fields(fieldsBuilder);
            }
            schemaBuilder.summaryclass(summaryBuilder);
        }
    }

    private void addRankProfilesConfig(SchemaInfoConfig.Schema.Builder schemaBuilder) {
        for (RankProfileInfo rankProfile : rankProfiles().values()) {
            var rankProfileConfig = new SchemaInfoConfig.Schema.Rankprofile.Builder()
                    .name(rankProfile.name())
                    .hasSummaryFeatures(rankProfile.hasSummaryFeatures())
                    .hasRankFeatures(rankProfile.hasRankFeatures())
                    .significance(new SchemaInfoConfig.Schema.Rankprofile.Significance.Builder()
                                          .useModel(rankProfile.useSignificanceModel()));
            rankProfile.explanation().ifPresent(rankProfileConfig::explanation);
            rankProfile.getMatchPhaseMaxHits().ifPresent(rankProfileConfig::matchPhaseMaxHits);
            rankProfile.getTotalMatchPhaseMaxHits().ifPresent(rankProfileConfig::totalMatchPhaseMaxHits);
            rankProfile.getTotalKeepRankCount().ifPresent(rankProfileConfig::totalKeepRankCount);
            rankProfile.getKeepRankCount().ifPresent(rankProfileConfig::keepRankCount);
            rankProfile.getTotalKeepRankCount().ifPresent(rankProfileConfig::totalKeepRankCount);
            rankProfile.getRerankCount().ifPresent(rankProfileConfig::rerankCount);
            rankProfile.getTotalRerankCount().ifPresent(rankProfileConfig::totalRerankCount);
            for (String sortFeature : rankProfile.sortFeatures()) {
                rankProfileConfig.sortFeature(sortFeature);
            }
            for (var input : rankProfile.inputs().entrySet()) {
                var inputConfig = new SchemaInfoConfig.Schema.Rankprofile.Input.Builder();
                inputConfig.name(input.getKey().toString());
                inputConfig.type(input.getValue().type().toString());
                Optional.ofNullable(rankProfile.inputExplanations().get(input.getKey())).ifPresent(inputConfig::explanation);
                input.getValue().defaultValue().ifPresent(value -> inputConfig.defaultValue(value.toString(true, true)));
                rankProfileConfig.input(inputConfig);
            }
            schemaBuilder.rankprofile(rankProfileConfig);
        }
    }

    /** Returns this type as a spec on the form following "field [name] type " in schemas. */
    private String toTypeSpec(DataType dataType) {
        if (dataType instanceof PrimitiveDataType)
            return dataType.getName();
        if (dataType instanceof AnnotationReferenceDataType annotationType)
            return "annotationreference<" + annotationType.getAnnotationType().getName() + ">";
        if (dataType instanceof ArrayDataType arrayType)
            return "array<" + toTypeSpec(arrayType.getNestedType()) + ">";
        if (dataType instanceof MapDataType mapType)
            return "map<" + toTypeSpec(mapType.getKeyType()) + "," + toTypeSpec(mapType.getValueType()) + ">";
        if (dataType instanceof ReferenceDataType referenceType)
            return "reference<" + toTypeSpec(referenceType.getTargetType()) + ">";
        if (dataType instanceof NewDocumentReferenceDataType referenceType)
            return "reference<" + toTypeSpec(referenceType.getTargetType()) + ">";
        if (dataType instanceof StructuredDataType structType)
            return structType.getName();
        if (dataType instanceof TensorDataType tensorType)
            return tensorType.getTensorType().toString();
        if (dataType instanceof WeightedSetDataType weightedSetDataType)
            return "weightedset<" + toTypeSpec(weightedSetDataType.getNestedType()) + ">";
        throw new IllegalArgumentException("Unknown data type " + dataType + " class " + dataType.getClass());
    }

    /** Collects the query input expression corresponding to the first embed expression, and the names of the output fields. */
    private static class EmbedderVisitor extends ExpressionVisitor {

        String inputExpression = null;
        final List<String> outputFields = new ArrayList<>();

        @Override
        protected void doVisit(Expression expression) {
            if (expression instanceof EmbedExpression embed && inputExpression == null)
                inputExpression = embed.requestedEmbedderId().map(id -> "embed(" + id + ", @input)").orElse("embed(@input)");
            else if (expression instanceof OutputExpression output)
                outputFields.add(output.getFieldName());
        }

    }

    /** A store of a *small* (in memory) amount of rank profile info. */
    public static final class RankProfileInfo {

        private final String name;
        private final boolean hasSummaryFeatures;
        private final boolean hasRankFeatures;
        private final Optional<Long> matchPhaseMaxHits;
        private final Optional<Long> totalMatchPhaseMaxHits;
        private final Optional<Integer> keepRankCount;
        private final Optional<Integer> totalKeepRankCount;
        private final Optional<Integer> rerankCount;
        private final Optional<Integer> totalRerankCount;
        private final boolean useSignificanceModel;
        private final Map<Reference, RankProfile.Input> inputs;
        private final List<String> sortFeatures;
        private final Optional<String> explanation;
        private final Map<Reference, String> inputExplanations;

        public RankProfileInfo(RankProfile profile) {
            this.name = profile.name();
            this.explanation = profile.getExplanation();
            this.inputExplanations = profile.getInputExplanations();
            this.hasSummaryFeatures =  ! profile.getSummaryFeatures().isEmpty();
            this.hasRankFeatures =  ! profile.getRankFeatures().isEmpty();
            this.inputs = profile.inputs();
            this.matchPhaseMaxHits = profile.getMatchPhase() == null ? Optional.empty()
                                                                     : profile.getMatchPhase().getMaxHits();
            this.totalMatchPhaseMaxHits = profile.getMatchPhase() == null ? Optional.empty()
                                                                          : profile.getMatchPhase().getTotalMaxHits();
            this.keepRankCount = profile.getKeepRankCount();
            this.totalKeepRankCount = profile.getTotalKeepRankCount();
            this.rerankCount = profile.getRerankCount();
            this.totalRerankCount = profile.getTotalRerankCount();
            useSignificanceModel = profile.useSignificanceModel();
            this.sortFeatures = profile.getSortFeatures().stream().map(feature -> feature.getName()).toList();
        }

        public String name() { return name; }
        public boolean hasSummaryFeatures() { return hasSummaryFeatures; }
        public boolean hasRankFeatures() { return hasRankFeatures; }
        public Optional<Long> getMatchPhaseMaxHits() { return matchPhaseMaxHits; }
        public Optional<Long> getTotalMatchPhaseMaxHits() { return totalMatchPhaseMaxHits; }
        public Optional<Integer> getKeepRankCount() { return keepRankCount; }
        public Optional<Integer> getTotalKeepRankCount() { return totalKeepRankCount; }
        public Optional<Integer> getRerankCount() { return rerankCount; }
        public Optional<Integer> getTotalRerankCount() { return totalRerankCount; }
        public boolean useSignificanceModel() { return useSignificanceModel; }
        public Map<Reference, RankProfile.Input> inputs() { return inputs; }
        public List<String> sortFeatures() { return sortFeatures; }
        public Optional<String> explanation() { return explanation; }
        public Map<Reference, String> inputExplanations() { return inputExplanations; }

    }

}
