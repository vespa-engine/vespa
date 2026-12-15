// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.schema.MapEvaluationTypeContext;
import com.yahoo.schema.parser.LabeledFeatureArguments;
import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.searchlib.rankingexpression.evaluation.NamedStringValue;
import com.yahoo.searchlib.rankingexpression.evaluation.StringValue;
import com.yahoo.searchlib.rankingexpression.rule.ConstantNode;
import com.yahoo.searchlib.rankingexpression.rule.ExpressionNode;
import com.yahoo.tensor.TensorType;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The labeled rank feature.
 *
 * @author bratseth
 */
public class LabeledFeature extends TypedRankFeature {

    @Override
    public String name() { return "labeled"; }

    /**
     * The type of labeled(variant, name: value, ...): a mapped dimension for each of the named arguments
     * fields, elements, label and label.N, with the cell type given by the celltype argument (default float).
     */
    @Override
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields) {
        if (reference.isIdentifier()) return Optional.empty();

        LabeledArguments arguments = labeledArguments(reference);
        validateLabeledArguments(reference, arguments);
        var builder = new TensorType.Builder(TensorType.Value.fromId(arguments.named().getOrDefault("celltype", "float")));
        for (var argument : arguments.named().entrySet()) {
            if ( ! LabeledFeatureArguments.isDimensionArgument(argument.getKey())) continue;
            String dimension = argument.getValue();
            if (builder.getDimension(dimension).isPresent())
                throw new IllegalArgumentException("Dimension name '" + dimension + "' is used more than once in " + reference);
            try {
                builder.mapped(dimension);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid dimension name '" + dimension + "' in " + reference + ": " + e.getMessage());
            }
        }
        return Optional.of(builder.build());
    }


    @Override
    public boolean requiresArguments() { return true; }

    /** The arguments of labeled: the variant, and the named arguments by name, in the order given */
    private record LabeledArguments(String variant, Map<String, String> named) {}

    /**
     * Returns the arguments of labeled(variant, name: value, ...), after checking their form: the output, the
     * variant (which must be given without quotes, although the backend would also accept it as a string), and
     * that the other arguments are distinct name: value pairs.
     */
    private static LabeledArguments labeledArguments(Reference reference) {
        TypedRankFeature.requireOnlyOutput(reference, "out");
        var args = reference.arguments().expressions();
        if (args.isEmpty())
            throw new IllegalArgumentException(reference.name() + " must have the variant ('bm25' or 'item') as its first argument");
        if (args.get(0) instanceof ConstantNode constant && constant.getValue() instanceof StringValue
            && ! (constant.getValue() instanceof NamedStringValue))
            throw new IllegalArgumentException("The first argument of " + reference + " must be 'bm25' or 'item' without quotes, " +
                                               "not " + args.get(0));
        String variant = args.get(0).toString();
        if ( ! variant.equals("bm25") && ! variant.equals("item"))
            throw new IllegalArgumentException("The first argument of " + reference + " must be 'bm25' or 'item', not '" + variant + "'");
        Map<String, String> named = new LinkedHashMap<>();
        for (int i = 1; i < args.size(); i++) {
            ExpressionNode arg = args.get(i);
            String formError = "Argument " + (i + 1) + " of " + reference + " must be of the form name: value, not " + arg;
            if ( ! (arg instanceof ConstantNode constant && constant.getValue() instanceof StringValue stringValue))
                throw new IllegalArgumentException(formError);
            String nameAndValue = stringValue.asString();
            int colon = nameAndValue.indexOf(':');
            if (colon < 0)
                throw new IllegalArgumentException(formError);
            String name = LabeledFeatureArguments.trim(nameAndValue.substring(0, colon));
            String value = LabeledFeatureArguments.trim(nameAndValue.substring(colon + 1));
            if (name.isEmpty() || value.isEmpty())
                throw new IllegalArgumentException(formError);
            if (named.put(name, value) != null)
                throw new IllegalArgumentException("Argument '" + name + "' of " + reference + " is given more than once");
        }
        return new LabeledArguments(variant, named);
    }

    /**
     * Validates the named arguments of labeled in the same way as the backend, except that the field is not
     * checked (other than that field '-', the labeled() query item wrappers, is only for the 'item' variant).
     * The dimension names are checked when building the type.
     */
    private static void validateLabeledArguments(Reference reference, LabeledArguments arguments) {
        Map<String, String> named = arguments.named();
        for (var argument : named.entrySet()) {
            String name = argument.getKey();
            String value = argument.getValue();
            switch (name) {
                case "field" -> {
                    if (arguments.variant().equals("bm25") && value.equals("-"))
                        throw new IllegalArgumentException("The 'bm25' variant of " + reference +
                                                           " has no scores for field '-' (the labeled() query item wrappers)");
                }
                case "celltype" -> {
                    try {
                        TensorType.Value.fromId(value);
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException("Argument 'celltype' of " + reference + " is invalid: " + e.getMessage());
                    }
                }
                default -> {
                    if ( ! LabeledFeatureArguments.isDimensionArgument(name))
                        throw new IllegalArgumentException("Unknown argument '" + name + "' of " + reference);
                }
            }
        }
        // 'label' gives the whole label; label.1, label.2, ... give its parts, in sequence
        boolean hasLabelParts = named.keySet().stream().anyMatch(LabeledFeatureArguments::isLabelPartName);
        if (named.containsKey("label") && hasLabelParts)
            throw new IllegalArgumentException("Arguments 'label' and 'label.N' of " + reference + " cannot be combined");
        for (int n = 2; n <= LabeledFeatureArguments.MAX_LABEL_PARTS; n++) {
            if (named.containsKey("label." + n) && ! named.containsKey("label." + (n - 1)))
                throw new IllegalArgumentException("Argument 'label." + n + "' of " + reference + " requires 'label." + (n - 1) + "'");
        }
        if ( ! named.containsKey("label") && ! hasLabelParts)
            throw new IllegalArgumentException(reference + " must have one of the arguments 'label' or 'label.1'");
    }

}
