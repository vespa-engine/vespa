// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation;

import com.yahoo.schema.Schema;
import com.yahoo.schema.derived.SchemaInfo;
import com.yahoo.schema.document.ComplexIndexFieldUtils;
import com.yahoo.schema.document.ImmutableSDField;
import com.yahoo.text.Text;
import com.yahoo.vespa.model.application.validation.Validation.Context;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;

import static java.util.logging.Level.WARNING;

/**
 * Validates that complex fields (of type struct or map) do not have any unsupported struct fields with 'indexing: index'.
 * Supported struct field indexes are listed in {@link ComplexIndexFieldUtils}; other struct field indexes
 * are not supported and will confuse the user if not validated.
 *
 * Only applies for indexed search clusters, where it also validates that struct field indexes do not use literal boost.
 * In other clusters, validates that struct fields have no index settings, as these only apply to struct field indexes.
 *
 * @author Geir Storli
 */
public class ComplexFieldsWithStructFieldIndexesValidator implements Validator {

    @Override
    public void validate(Context context) {
        for (var cluster : context.model().getSearchClusters()) {
            for (var spec : cluster.schemas().values()) {
                if (spec.getIndexMode() == SchemaInfo.IndexMode.INDEX) {
                    validateComplexFields(cluster.getClusterName(), spec.fullSchema(), context);
                    validateNoLiteralOnStructFieldIndexes(spec.fullSchema());
                } else {
                    validateNoStructFieldIndexSettings(cluster.getClusterName(), spec.fullSchema());
                }
            }
        }
    }

    private static void validateComplexFields(String clusterName, Schema schema, Context context) {
        var mode = ComplexIndexFieldUtils.Mode.of(schema);
        String unsupportedFields = schema.allFields()
                .filter(field -> ! ComplexIndexFieldUtils.unsupportedIndexedStructFields(field, mode).isEmpty())
                .map(field -> toString(field, mode))
                .collect(Collectors.joining(", "));

        if (unsupportedFields.isEmpty()) return;

        if (mode != ComplexIndexFieldUtils.Mode.IGNORE) {
            throw new IllegalArgumentException(Text.format(
                    "For cluster '%s', schema '%s': The following complex fields have struct fields with 'indexing: index' " +
                            "which is not supported: %s. " +
                            "Remove setting or change to 'indexing: attribute' if needed for matching.",
                    clusterName, schema.getName(), unsupportedFields));

        } else {
            context.deployState().getDeployLogger().logApplicationPackage(
                    WARNING,
                    Text.format("For cluster '%s', schema '%s': The following complex fields have struct fields with 'indexing: index' which is not supported and has no effect: %s. " +
                                        "Remove setting or change to 'indexing: attribute' if needed for matching.",
                                clusterName, schema.getName(), unsupportedFields));
        }


    }

    /**
     * Literal boost is not implemented for struct field indexes. It is only rejected for supported struct field
     * indexes, as 'rank: literal' was accepted (and ignored) in struct-field blocks before these were supported.
     */
    private static void validateNoLiteralOnStructFieldIndexes(Schema schema) {
        var mode = ComplexIndexFieldUtils.Mode.of(schema);
        schema.allFields()
              .flatMap(field -> ComplexIndexFieldUtils.supportedIndexedStructFields(field, mode).stream())
              .filter(structField -> structField.getRanking().isLiteral())
              .findFirst()
              .ifPresent(structField -> {
                  throw new IllegalArgumentException("For schema '" + schema.getName() + "', field '" + structField.getName() +
                                                     "': 'rank: literal' is not supported for struct field indexes.");
              });
    }

    /** Index settings in struct-field blocks only apply to struct field indexes, which only exist in indexed search. */
    private static void validateNoStructFieldIndexSettings(String clusterName, Schema schema) {
        String fieldsWithSettings = schema.allFields()
                .flatMap(field -> ComplexIndexFieldUtils.indexedStructFields(field).stream())
                .filter(structField -> ! structField.getStructFieldIndexSettings().isEmpty())
                .map(structField -> structField.getName() + " (" + String.join(", ", structField.getStructFieldIndexSettings()) + ")")
                .collect(Collectors.joining(", "));
        if (fieldsWithSettings.isEmpty()) return;
        throw new IllegalArgumentException(Text.format(
                "For cluster '%s', schema '%s': The following struct fields have index settings, which are only " +
                        "supported for struct field indexes in indexed search: %s.",
                clusterName, schema.getName(), fieldsWithSettings));
    }

    private static String toString(ImmutableSDField field, ComplexIndexFieldUtils.Mode mode) {
        var structFields = ComplexIndexFieldUtils.unsupportedIndexedStructFields(field, mode);
        // When struct field indexes are not enabled at all, the reason is the same for all of them
        if ( ! mode.allowsIndexing())
            return field.getName() + " (" + structFields.stream().map(ImmutableSDField::getName).collect(Collectors.joining(", ")) + ")";
        // Group struct fields by reason, so each reason is only mentioned once
        var fieldsByReason = new LinkedHashMap<String, List<String>>();
        for (var structField : structFields) {
            String reason = ComplexIndexFieldUtils.unsupportedReason(field, structField, mode).orElseThrow();
            fieldsByReason.computeIfAbsent(reason, __ -> new ArrayList<>()).add(structField.getName());
        }
        return field.getName() + " (" + fieldsByReason.entrySet().stream()
                                                      .map(entry -> String.join(", ", entry.getValue()) + ": " + entry.getKey())
                                                      .collect(Collectors.joining("; ")) + ")";
    }

}
