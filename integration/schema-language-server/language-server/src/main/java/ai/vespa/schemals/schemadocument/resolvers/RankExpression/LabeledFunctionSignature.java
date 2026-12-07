package ai.vespa.schemals.schemadocument.resolvers.RankExpression;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;

import ai.vespa.schemals.common.SchemaDiagnostic;
import ai.vespa.schemals.context.ParseContext;
import ai.vespa.schemals.index.FieldIndex.IndexingType;
import ai.vespa.schemals.schemadocument.resolvers.RankExpression.argument.ArgumentUtils;
import ai.vespa.schemals.schemadocument.resolvers.RankExpression.argument.EnumArgument;
import ai.vespa.schemals.schemadocument.resolvers.RankExpression.argument.FieldArgument;
import ai.vespa.schemals.schemadocument.resolvers.RankExpression.argument.LabeledNamedArgument;
import ai.vespa.schemals.schemadocument.resolvers.RankExpression.argument.LabeledNamedArgument.NameAndValue;
import ai.vespa.schemals.tree.rankingexpression.RankNode;

import static com.yahoo.schema.parser.LabeledFeatureArguments.FIELD;
import static com.yahoo.schema.parser.LabeledFeatureArguments.LABEL;
import static com.yahoo.schema.parser.LabeledFeatureArguments.MAX_LABEL_PARTS;
import static com.yahoo.schema.parser.LabeledFeatureArguments.isDimensionArgument;
import static com.yahoo.schema.parser.LabeledFeatureArguments.isValidName;
import static com.yahoo.schema.parser.LabeledFeatureArguments.labelPartName;

/**
 * The signature of the 'labeled' rank feature: labeled(variant, name: value, ...), where the variant is
 * 'bm25' or 'item'. In addition to checking each argument, this checks the rules which apply across the
 * named arguments, in the same way as config-model and the backend.
 */
public class LabeledFunctionSignature extends FunctionSignature {

    private static final List<String> variants = List.of("bm25", "item");

    public LabeledFunctionSignature() {
        super(List.of(new EnumArgument("variant", variants), new LabeledNamedArgument()), Set.of("", "out"), true);
    }

    @Override
    int matchScore(List<RankNode> arguments) {
        // There is only one signature, and it should always be selected to get specific error messages.
        // Forcing a score of at least 1 must be revisited if another signature is ever added for 'labeled'.
        return Math.max(1, super.matchScore(arguments));
    }

    @Override
    List<Diagnostic> handleArgumentList(ParseContext context, List<RankNode> arguments) {
        if (arguments.isEmpty()) {
            // a bare 'labeled' may be a constant or an input, and 'labeled()' is reported by LabeledFunction
            return List.of();
        }
        List<Diagnostic> diagnostics = new ArrayList<>(super.handleArgumentList(context, arguments));
        RankNode variant = arguments.get(0);
        String variantName = variant.getSchemaNode().getText().trim();
        // the variant is missing, and the first argument is one of the named arguments (possibly quoted)
        Optional<NameAndValue> namedVariant = LabeledNamedArgument.nameAndValue(variant);
        if (!variants.contains(variantName)) {
            // not a reference to anything else either
            ArgumentUtils.removeNodeSymbols(context, variant);
            if (namedVariant.isPresent()) {
                diagnostics.add(error(variant, "The first argument must be the variant, 'bm25' or 'item'."));
            } else if (LabeledNamedArgument.isQuotedString(variant)) {
                diagnostics.add(error(variant, "The first argument must be 'bm25' or 'item' without quotes."));
            } else {
                diagnostics.add(error(variant, "The first argument must be 'bm25' or 'item'."));
            }
        }

        Map<String, RankNode> named = new HashMap<>();
        Map<String, String> values = new HashMap<>();
        Map<String, RankNode> dimensions = new HashMap<>();
        for (RankNode argument : arguments.subList(1, arguments.size())) {
            Optional<NameAndValue> nameAndValue = LabeledNamedArgument.nameAndValue(argument);
            if (nameAndValue.isEmpty()) {
                continue;
            }
            String name = nameAndValue.get().name();
            String value = nameAndValue.get().value();
            if (named.putIfAbsent(name, argument) != null) {
                diagnostics.add(error(argument, "Argument '" + name + "' is given more than once."));
                continue;
            }
            values.put(name, value);
            if (isDimensionArgument(name) && dimensions.putIfAbsent(value, argument) != null) {
                diagnostics.add(error(argument, "Dimension name '" + value + "' is used more than once."));
            }
        }
        if ("bm25".equals(variantName) && LabeledNamedArgument.ITEM_WRAPPER_FIELD.equals(values.get(FIELD))) {
            diagnostics.add(error(named.get(FIELD),
                                  "The 'bm25' variant has no scores for field '-' (the labeled() query item wrappers)."));
        }
        RankNode field = named.get(FIELD);
        if (field != null) {
            // the 'bm25' variant requires an index field, as in the backend
            LabeledNamedArgument.registerField(context, field, "bm25".equals(variantName)
                                                               ? EnumSet.of(IndexingType.INDEX)
                                                               : FieldArgument.IndexAttributeType);
        }
        // an invalid label argument (e.g. label.5) is reported as such, and not also as a missing label
        boolean hasInvalidLabel = named.keySet().stream()
                                       .anyMatch(name -> name.startsWith(LABEL) && !isValidName(name));
        // nor is a label given in place of the variant, which is reported as a missing variant
        boolean labelAsVariant = namedVariant.map(argument -> argument.name().startsWith(LABEL)).orElse(false);
        boolean hasLabelParts = false;
        for (int n = 1; n <= MAX_LABEL_PARTS; n++) {
            RankNode part = named.get(labelPartName(n));
            if (part == null) {
                continue;
            }
            hasLabelParts = true;
            if (n > 1 && !named.containsKey(labelPartName(n - 1))) {
                diagnostics.add(error(part, "Argument '" + labelPartName(n) + "' requires '" + labelPartName(n - 1) + "'."));
            }
        }
        RankNode label = named.get(LABEL);
        if (label != null && hasLabelParts) {
            diagnostics.add(error(label, "Arguments 'label' and 'label.N' cannot be combined."));
        }
        if (label == null && !hasLabelParts && !hasInvalidLabel && !labelAsVariant) {
            diagnostics.add(error(variant, "One of the arguments 'label' or 'label.1' is required."));
        }
        return diagnostics;
    }

    private static Diagnostic error(RankNode node, String message) {
        return new SchemaDiagnostic.Builder()
            .setRange(node.getRange())
            .setMessage(message)
            .setSeverity(DiagnosticSeverity.Error)
            .build();
    }

    @Override
    public String toString() {
        return "(bm25|item,name:value,...)";
    }
}
