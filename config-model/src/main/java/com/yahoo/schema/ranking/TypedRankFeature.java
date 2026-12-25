// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.ranking;

import com.yahoo.searchlib.ranking.features.FeatureNames;
import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.searchlib.rankingexpression.rule.ExpressionNode;
import com.yahoo.searchlib.rankingexpression.rule.NameNode;
import com.yahoo.searchlib.rankingexpression.rule.ReferenceNode;
import com.yahoo.tensor.TensorType;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Superclass of all classes representing a rank feature which produces a (non-scalar) tensor.
 *
 * @author bratseth
 */
public abstract class TypedRankFeature {

    /** Returns the name of this feature. */
    public abstract String name();

    /**
     * Returns the type of the given reference to this feature, or empty if it cannot be resolved.
     * Override this too if the feature needs the names of the array of struct or map fields.
     *
     * @param arrayOfStructFields the names of the array of struct or map fields, or empty if unknown
     */
    public Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> arrayOfStructFields) {
        return resolveType(reference, featureTypes);
    }

    /** Returns the type of the given reference to this feature, or empty if it cannot be resolved. */
    protected abstract Optional<TensorType> resolveType(Reference reference, Map<Reference, TensorType> featureTypes);

    /** Returns whether this feature requires arguments, such that a bare identifier is not the feature. */
    public boolean requiresArguments() { return true; }

    /** Throws if the given feature reference has an output other than the given one, the only output of the feature */
    protected static void requireOnlyOutput(Reference reference, String output) {
        if (reference.output() != null && ! reference.output().equals(output))
            throw new IllegalArgumentException(reference + " has no output '" + reference.output() +
                                               "': the only output of " + reference.name() + " is '" + output + "'");
    }

    /** Returns the argument at this index, or null if none. */
    protected static ExpressionNode argument(int index, Reference reference) {
        if (reference.arguments().size() <= index) return null;
        return reference.arguments().expressions().get(index);
    }

    /**
     * Returns the argument at this index as a dimension name.
     *
     * @throws IllegalArgumentException if the argument is missing or is not a name
     */
    protected static String dimensionArgument(int index, Reference reference) {
        ExpressionNode argument = argument(index, reference);
        if (argument instanceof NameNode || argument instanceof ReferenceNode ref && ref.reference().isIdentifier())
            return argument.toString();
        throw new IllegalArgumentException("The " + ordinal(index) + " argument of " + reference.name() +
                                           " must be a dimension name, not " + argument);
    }

    private static String ordinal(int index) {
        return switch (index) {
            case 0 -> "first";
            case 1 -> "second";
            case 2 -> "third";
            default -> "#" + (index + 1);
        };
    }

    /**
     * Returns the dimension of a feature whose first argument is a simple feature, such as attribute(name),
     * and whose optional second argument is the dimension name. Without it, the dimension is the argument
     * of the simple feature.
     */
    protected static String resolveDimension(Reference reference) {
        ExpressionNode arg0 = argument(0, reference);
        if ( ! (arg0 instanceof ReferenceNode arg0ref && FeatureNames.isSimpleFeature(arg0ref.reference())))
            throw new IllegalArgumentException("The first argument of " + reference.name() +
                                               " must be a simple feature, not " + arg0);
        if (argument(1, reference) == null)
            return arg0ref.reference().arguments().expressions().get(0).toString();
        return dimensionArgument(1, reference);
    }

    /** Returns an instance of each subclass of this. */
    public static List<TypedRankFeature> all() {
        return List.of(new Bm25ForLabelsFeature(),
                       new ClosestFeature(),
                       new ElementwiseFeature(),
                       new LabeledFeature(),
                       new MatchesForLabelsFeature(),
                       new QueryTermDocumentFrequencyFeature(),
                       new TensorFromLabelsFeature(),
                       new TensorFromLabelsWithOffsetFeature(),
                       new TensorFromStructsFeature(),
                       new TensorFromWeightedSetFeature());
    }

}
