package ai.vespa.schemals.schemadocument.resolvers.RankExpression.argument;

import java.util.Optional;
import java.util.Set;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;

import com.yahoo.searchlib.rankingexpression.evaluation.NamedStringValue;
import com.yahoo.searchlib.rankingexpression.evaluation.StringValue;
import com.yahoo.searchlib.rankingexpression.rule.ConstantNode;
import com.yahoo.tensor.TensorType;

import ai.vespa.schemals.common.SchemaDiagnostic;
import ai.vespa.schemals.common.SchemaDiagnostic.DiagnosticCode;
import ai.vespa.schemals.context.ParseContext;
import ai.vespa.schemals.index.FieldIndex.IndexingType;
import ai.vespa.schemals.index.Symbol;
import ai.vespa.schemals.index.Symbol.SymbolStatus;
import ai.vespa.schemals.index.Symbol.SymbolType;
import ai.vespa.schemals.parser.rankingexpression.ast.BaseNode;
import ai.vespa.schemals.schemadocument.resolvers.RankExpression.argument.FieldArgument.UnresolvedFieldArgument;
import ai.vespa.schemals.tree.CSTUtils;
import ai.vespa.schemals.tree.SchemaNode;
import ai.vespa.schemals.tree.rankingexpression.RankNode;

import static com.yahoo.schema.parser.LabeledFeatureArguments.CELL_TYPE;
import static com.yahoo.schema.parser.LabeledFeatureArguments.FIELD;
import static com.yahoo.schema.parser.LabeledFeatureArguments.NAMES;
import static com.yahoo.schema.parser.LabeledFeatureArguments.isDimensionArgument;
import static com.yahoo.schema.parser.LabeledFeatureArguments.isValidName;
import static com.yahoo.schema.parser.LabeledFeatureArguments.trim;

/**
 * A named argument of the 'labeled' rank feature, of the form name: value, or the same as a quoted
 * string, "name:value", as config-model and the backend also accept. The name is one of those
 * in {@link com.yahoo.schema.parser.LabeledFeatureArguments#NAMES}.
 */
public class LabeledNamedArgument implements Argument {

    /** The field of the labeled() query item wrappers, which only the 'item' variant has */
    public static final String ITEM_WRAPPER_FIELD = "-";

    /**
     * The name and value of a named argument, with the same whitespace removed as in config-model and the backend.
     *
     * @param quoted whether the argument was given as a quoted string, "name:value"
     */
    public record NameAndValue(String name, String value, boolean quoted) {}

    /** Returns the name and value of the given argument, or empty if it is not of the form name: value */
    public static Optional<NameAndValue> nameAndValue(RankNode node) {
        if (node.isTaggedArgument()) {
            return Optional.of(new NameAndValue(trim(node.getTagKey()), trim(node.getTagValue()), false));
        }
        Optional<String> string = quotedString(node.getSchemaNode());
        if (string.isEmpty()) {
            return Optional.empty();
        }
        int colon = string.get().indexOf(':');
        if (colon < 0) {
            return Optional.empty();
        }
        String name = trim(string.get().substring(0, colon));
        String value = trim(string.get().substring(colon + 1));
        if (name.isEmpty() || value.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new NameAndValue(name, value, true));
    }

    /** Returns whether the given argument is a quoted string */
    public static boolean isQuotedString(RankNode node) {
        return !node.isTaggedArgument() && quotedString(node.getSchemaNode()).isPresent();
    }

    /** Returns the value of the given node if it is a string constant (and not a name: value pair), and nothing else */
    private static Optional<String> quotedString(SchemaNode node) {
        if (node.getOriginalRankExpressionNode() instanceof BaseNode baseNode
                && baseNode.expressionNode instanceof ConstantNode constant) {
            if (constant.getValue() instanceof StringValue stringValue && !(stringValue instanceof NamedStringValue)) {
                return Optional.of(stringValue.asString());
            }
            return Optional.empty();
        }
        // look through nodes which only wrap a single child, e.g. expression -> argExpression -> ...
        if (node.size() != 1) {
            return Optional.empty();
        }
        return quotedString(node.get(0).getSchemaNode());
    }

    @Override
    public int getStrictness() {
        return 8;
    }

    @Override
    public String displayString() {
        return "name:value";
    }

    private static boolean hasValue(RankNode node) {
        SchemaNode valueNode = node.getTagValueNode();
        if (valueNode == null) {
            return false;
        }
        // an integer is accepted here, and reported as an invalid dimension name or cell type by valueError
        if (RankNode.tagValueIsIdentifier(valueNode) || RankNode.tagValueIsString(valueNode)
                || RankNode.tagValueIsInteger(valueNode)) {
            return !trim(node.getTagValue()).isEmpty();
        }
        return false;
    }

    private static Optional<String> cellTypeError(String cellType) {
        try {
            TensorType.Value.fromId(cellType);
            return Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.of(e.getMessage());
        }
    }

    private static Optional<String> dimensionError(String dimension) {
        try {
            TensorType.Dimension.mapped(dimension);
            return Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.of("Invalid dimension name '" + dimension + "': " + e.getMessage());
        }
    }

    /** Returns the error in the value of the given argument, if any */
    private static Optional<String> valueError(NameAndValue argument) {
        if (CELL_TYPE.equals(argument.name())) {
            return cellTypeError(argument.value());
        }
        if (isDimensionArgument(argument.name())) {
            return dimensionError(argument.value());
        }
        return Optional.empty();
    }

    @Override
    public boolean validateArgument(RankNode node) {
        if (node.isTaggedArgument() && !hasValue(node)) {
            return false;
        }
        Optional<NameAndValue> argument = nameAndValue(node);
        return argument.isPresent() && isValidName(argument.get().name()) && valueError(argument.get()).isEmpty();
    }

    /**
     * Registers the value of the given 'field' argument as a reference to a field, which must have one of the
     * given indexing types. This is done by the signature, which knows the variant: the 'bm25' variant requires
     * an index field. Does nothing for a quoted argument, which has no node for the field name, for field '-'
     * (the labeled() query item wrappers), and for an argument which is not of the form field: value.
     */
    public static void registerField(ParseContext context, RankNode node, Set<IndexingType> indexingTypes) {
        if (!node.isTaggedArgument() || !hasValue(node)) {
            return;
        }
        Optional<NameAndValue> argument = nameAndValue(node);
        if (argument.isEmpty() || !FIELD.equals(argument.get().name())
                || ITEM_WRAPPER_FIELD.equals(argument.get().value())) {
            return;
        }
        SchemaNode valueLeaf = RankNode.resolveTagValueLeaf(node.getTagValueNode());
        Optional<Symbol> scope = CSTUtils.findScope(valueLeaf);
        valueLeaf.setSymbol(SymbolType.FIELD, context.fileURI(), scope.orElse(null), node.getTagValue());
        valueLeaf.getSymbol().setStatus(SymbolStatus.UNRESOLVED);
        context.addUnresolvedFieldArgument(new UnresolvedFieldArgument(
            valueLeaf, FieldArgument.AnyFieldType, indexingTypes));
    }

    @Override
    public Optional<Diagnostic> parseArgument(ParseContext context, RankNode node) {
        Optional<NameAndValue> argument = nameAndValue(node);
        if (argument.isEmpty() || (node.isTaggedArgument() && !hasValue(node))) {
            SchemaNode valueNode = node.getTagValueNode();
            if (node.isTaggedArgument() && valueNode != null) {
                return Optional.of(error(valueNode, "The argument must be of the form " + node.getTagKey() + ": value."));
            }
            return Optional.of(error(node.getSchemaNode(), "The argument must be of the form name: value."));
        }
        String name = argument.get().name();
        if (!isValidName(name)) {
            if (node.isTaggedArgument() && hasNonDigitSuffix(name)) {
                // e.g. label.0x1: already reported by the parser
                return Optional.empty();
            }
            return Optional.of(error(node.getSchemaNode(), "Unknown argument '" + name + "'. Valid arguments are: " +
                                                           String.join(", ", NAMES) + "."));
        }
        // the field depends on the variant, and is registered by the signature (see registerField)
        Optional<String> valueError = valueError(argument.get());
        if (valueError.isEmpty()) {
            return Optional.empty();
        }
        if (argument.get().quoted()) {
            // the name and value are inside a string, which is the only node to report on
            return Optional.of(error(node.getSchemaNode(), valueError.get()));
        }
        SchemaNode valueNode = node.getTagValueNode();
        if (CELL_TYPE.equals(name)) {
            return Optional.of(new SchemaDiagnostic.Builder()
                .setRange(valueNode.getRange())
                .setMessage(valueError.get())
                .setSeverity(DiagnosticSeverity.Error)
                .setCode(DiagnosticCode.INVALID_TYPE)
                .build());
        }
        // the value names a dimension of the tensor
        return Optional.of(error(valueNode, valueError.get()));
    }

    /**
     * Returns whether the given name has a suffix after a dot which is not only digits, e.g. label.1L or label.1.5.
     * The identifier before the suffix has no dots, so the suffix starts at the first one.
     */
    private static boolean hasNonDigitSuffix(String name) {
        int dot = name.indexOf('.');
        return dot >= 0 && !name.substring(dot + 1).matches("[0-9]+");
    }

    private static Diagnostic error(SchemaNode target, String message) {
        return new SchemaDiagnostic.Builder()
            .setRange(target.getRange())
            .setMessage(message)
            .setSeverity(DiagnosticSeverity.Error)
            .build();
    }
}
