// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation.change.search;

import com.yahoo.component.ComponentId;
import com.yahoo.component.ComponentSpecification;
import com.yahoo.config.application.api.ValidationId;
import com.yahoo.document.DataType;
import com.yahoo.config.model.producer.UserConfigRepo;
import com.yahoo.config.provision.ClusterSpec;
import com.yahoo.schema.Schema;
import com.yahoo.schema.document.ImmutableSDField;
import com.yahoo.vespa.config.ConfigDefinitionKey;
import com.yahoo.vespa.config.ConfigPayload;
import com.yahoo.vespa.indexinglanguage.ExpressionConverter;
import com.yahoo.vespa.indexinglanguage.expressions.Expression;
import com.yahoo.vespa.indexinglanguage.expressions.OutputExpression;
import com.yahoo.vespa.indexinglanguage.expressions.ScriptExpression;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.application.validation.Validation;
import com.yahoo.vespa.model.application.validation.change.VespaConfigChangeAction;
import com.yahoo.vespa.model.application.validation.change.VespaReindexAction;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;
import com.yahoo.vespa.model.container.component.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Collects actions from indexing changes given a schema.
 *
 * @author geirst
 */
public class IndexingChangeValidator {

    private static final ConfigDefinitionKey openNlpConfig = new ConfigDefinitionKey("open-nlp", "ai.vespa.opennlp");

    private final ClusterSpec.Id id;
    private final Schema currentSchema;
    private final Schema nextSchema;
    private final boolean currentIsStreaming;
    private final boolean nextIsStreaming;
    private final Validation.ChangeContext context;

    public IndexingChangeValidator(ClusterSpec.Id id,
                                   Schema currentSchema, boolean currentIsStreaming,
                                   Schema nextSchema, boolean nextIsStreaming,
                                   Validation.ChangeContext context) {
        this.id = id;
        this.currentSchema = currentSchema;
        this.nextSchema = nextSchema;
        this.currentIsStreaming = currentIsStreaming;
        this.nextIsStreaming = nextIsStreaming;
        this.context = context;
    }

    public List<VespaConfigChangeAction> validate() {
        List<VespaConfigChangeAction> actions = new ArrayList<>();
        addActionsFromLinguisticsChanges(actions);
        addActionsFromFieldChanges(actions);
        return actions;
    }

    private void addActionsFromLinguisticsChanges(List<VespaConfigChangeAction> actions) {
        if (context.deployState().getPreviousModel().isEmpty()) return;
        if (nextSchema.allConcreteFieldsWithSubFields().stream().noneMatch(IndexingChangeValidator::isTextIndex)) return;
        var currentCluster = indexingClusterIn(context.previousModel());
        var nextCluster = indexingClusterIn(context.model());
        List<String> changes = new ArrayList<>();

        var currentLinguistics = linguisticsIn(currentCluster);
        var nextLinguistics = linguisticsIn(nextCluster);
        var removed = difference(currentLinguistics, nextLinguistics);
        var added = difference(nextLinguistics, currentLinguistics);
        if ( ! removed.isEmpty() || ! added.isEmpty())
            changes.add("Removed " + describe(removed) + ", added " + describe(added));

        // Special-case this config because it is typically set on the container, not the component,
        // since the component here is the default provider.
        var currentOpenNlpConfig = openNlpConfigIn(currentCluster);
        var nextOpenNlpConfig = openNlpConfigIn(nextCluster);
        if ( ! currentOpenNlpConfig.equals(nextOpenNlpConfig))
            changes.add(openNlpConfig + " in container cluster '" + nextCluster.getName() + "' changed from " +
                        currentOpenNlpConfig.orElse("nothing") + " to " + nextOpenNlpConfig.orElse("nothing"));

        if (changes.isEmpty()) return;
        // Changes coming with a new Vespa version are caused by the platform, not the application, so they
        // should not require a validation override: Reindex without a validation id in that case.
        var validationId = context.previousModel().version().equals(context.model().version()) ? ValidationId.indexingChange : null;
        actions.add(VespaReindexAction.of(id, validationId, "Linguistics changed: " + String.join("; ", changes)));
    }

    /** Returns whether this field is indexed using linguistics, i.e. is a string (or collection of strings) index. */
    private static boolean isTextIndex(ImmutableSDField field) {
        return field.doesIndexing() && field.isOfTypeOrNested(DataType.STRING);
    }

    /**
     * Returns the linguistics components and providers in the given cluster. These are identified by their class name ending in 'Linguistics' or
     * 'LinguisticsProvider', as implementations may be in bundles not available to the config model.
     * This includes all components, whether declared in the application package or added by the config model.
     */
    // TODO: We should add component types representing linguistics and linguistics-providers to
    //       avoid relying on name suffixes.
    private Set<LinguisticsComponent> linguisticsIn(ApplicationContainerCluster indexingCluster) {
        Set<LinguisticsComponent> linguistics = new LinkedHashSet<>();
        for (Component<?, ?> component : indexingCluster.getAllComponents()) {
            String className = component.getClassId().getName();
            if ( ! className.endsWith("Linguistics") && ! className.endsWith("LinguisticsProvider")) continue;
            linguistics.add(LinguisticsComponent.of(component));
        }
        return linguistics;
    }

    /** Returns the container cluster indexing for this content cluster in the given model. */
    private ApplicationContainerCluster indexingClusterIn(VespaModel model) {
        String indexingClusterName = model.getContentClusters().get(id.value()).getSearch()
                                          .getIndexingDocproc().getClusterName(id.value());
        return model.getContainerClusters().values().stream()
                    .filter(cluster -> cluster.getName().equals(indexingClusterName))
                    .findFirst().orElseThrow();
    }

    /**
     * Returns the open-nlp config set on the given cluster itself, if any.
     * This is checked specially as it is used by the implicit default linguistics provider, and is therefore
     * naturally set on the container cluster rather than on a component.
     */
    private static Optional<String> openNlpConfigIn(ApplicationContainerCluster cluster) {
        return Optional.ofNullable(cluster.getUserConfigs().get(openNlpConfig))
                       .map(config -> ConfigPayload.fromBuilder(config).toString(true));
    }

    /** Returns the components in a which are not in b. */
    private static Set<LinguisticsComponent> difference(Set<LinguisticsComponent> a, Set<LinguisticsComponent> b) {
        Set<LinguisticsComponent> difference = new LinkedHashSet<>(a);
        difference.removeAll(b);
        return difference;
    }

    private static String describe(Set<LinguisticsComponent> components) {
        if (components.isEmpty()) return "nothing";
        return components.stream().map(LinguisticsComponent::describe).collect(Collectors.joining(", "));
    }

    private void addActionsFromFieldChanges(List<VespaConfigChangeAction> actions) {
        for (ImmutableSDField nextField : new LinkedHashSet<>(nextSchema.allConcreteFields())) {
            ImmutableSDField currentField = currentSchema.getConcreteField(nextField.getName());
            var action = currentField == null ? actionFromAdditionOf(nextField)
                                              : actionFromChangeOf(currentField, nextField);
            action.ifPresent(actions::add);
        }
    }

    private Optional<VespaConfigChangeAction> actionFromAdditionOf(ImmutableSDField nextField) {
        if (!nextField.isExtraField()) return Optional.empty(); // New document fields can't be populated by indexing
        return Optional.of(VespaReindexAction.of(id,
                                                 null,
                                                 "Non-document field '" + nextField.getName() +
                                                 "' added; this may be populated by reindexing"));
    }

    private Optional<VespaConfigChangeAction> actionFromChangeOf(ImmutableSDField currentField, ImmutableSDField nextField) {
        boolean changed = false;
        ChangeMessageBuilder messageBuilder = new ChangeMessageBuilder(nextField.getName());
        var changeMessageBuilder = new IndexingScriptChangeMessageBuilder(currentSchema, currentField, nextSchema, nextField);
        ScriptExpression currentScript = currentField.getIndexingScript();
        ScriptExpression nextScript = nextField.getIndexingScript();
        if ( ! equalScripts(currentScript, nextScript)) {
            changeMessageBuilder.populate(messageBuilder);
            messageBuilder.addChange("indexing script", currentScript.toString(), nextScript.toString());
            changed = true;
        }
        // Struct fields with 'indexing: index' are indexed by a script derived for the complex field as a whole
        ScriptExpression currentStructFieldScript = structFieldIndexingScript(currentField, currentIsStreaming);
        ScriptExpression nextStructFieldScript = structFieldIndexingScript(nextField, nextIsStreaming);
        if ( ! currentStructFieldScript.equals(nextStructFieldScript)) {
            ChangeMessageBuilder structFieldMessageBuilder = new ChangeMessageBuilder(nextField.getName());
            changeMessageBuilder.populateStructFieldIndexes(structFieldMessageBuilder);
            if (structFieldMessageBuilder.isEmpty()) // a change not described by the message builder
                messageBuilder.addChange("struct field indexing script",
                                         currentStructFieldScript.toString(), nextStructFieldScript.toString());
            else
                messageBuilder.addChanges(structFieldMessageBuilder);
            changed = true;
        }
        if ( ! changed) return Optional.empty();
        return Optional.of(VespaReindexAction.of(id, ValidationId.indexingChange, messageBuilder.build()));
    }

    /** Returns the struct field indexing script which is used for the given field, which is none in streaming mode. */
    private static ScriptExpression structFieldIndexingScript(ImmutableSDField field, boolean streaming) {
        if (streaming) return new ScriptExpression();
        return field.getStructFieldIndexingScript();
    }

    static boolean equalScripts(ScriptExpression currentScript, ScriptExpression nextScript) {
        // Output expressions are specifying in which context a field value is used (attribute, index, summary),
        // and do not affect how the field value is generated in the indexing doc proc.
        // The output expressions are therefore removed before doing the comparison.
        // Validating the addition / removal of attribute and index aspects are handled in other validators.
        return removeOutputExpressions(currentScript).equals(removeOutputExpressions(nextScript));
    }

    private static Expression removeOutputExpressions(ScriptExpression script) {
        return new OutputExpressionRemover().convert(script);
    }

    private static class OutputExpressionRemover extends ExpressionConverter {

        @Override
        protected boolean shouldConvert(Expression exp) {
            return exp instanceof OutputExpression;
        }

        @Override
        protected Expression doConvert(Expression exp) {
            if (exp instanceof OutputExpression) {
                return null;
            }
            return exp;
        }

    }

    /** The aspects of a linguistics component which determine how it processes text, with value equality. */
    private record LinguisticsComponent(ComponentId id,
                                        ComponentSpecification classId,
                                        ComponentSpecification bundle,
                                        Map<ConfigDefinitionKey, String> config) {

        static LinguisticsComponent of(Component<?, ?> component) {
            UserConfigRepo configs = component.getUserConfigs();
            Map<ConfigDefinitionKey, String> config = new LinkedHashMap<>();
            configs.configsProduced().stream()
                   .sorted(Comparator.comparing(ConfigDefinitionKey::toString))
                   .forEach(key -> config.put(key, ConfigPayload.fromBuilder(configs.get(key)).toString(true)));
            return new LinguisticsComponent(component.getComponentId(),
                                            component.getClassId(),
                                            component.model.bundleInstantiationSpec.bundle,
                                            config);
        }

        String describe() {
            StringBuilder b = new StringBuilder("component " + classId);
            if ( ! classId.stringValue().equals(id.stringValue()))
                b.append(": ").append(id);
            config.forEach((key, payload) -> b.append(", ").append(key).append(": ").append(payload));
            return b.toString();
        }

    }

}
