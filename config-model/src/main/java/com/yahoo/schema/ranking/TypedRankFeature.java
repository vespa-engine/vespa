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

    /** Returns the type of the given reference to this feature, or empty if it cannot be resolved. */
    public abstract Optional<TensorType> type(Reference reference, Map<Reference, TensorType> featureTypes, Optional<Set<String>> elementwiseMatchesFields);

    /** Returns whether this feature require arguments, such that a bare identifier is not the feature. */
    public boolean requiresArguments() { return false; }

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

    protected String resolveDimension(Reference reference) {
        String dimension = null;
        ExpressionNode arg0 = argument(0, reference);
        ExpressionNode arg1 = argument(1, reference);
        if (arg0 instanceof ReferenceNode arg0ref && FeatureNames.isSimpleFeature(arg0ref.reference())) {
            if (arg1 == null) {
                dimension = arg0ref.reference().arguments().expressions().get(0).toString();
            }
        } else {
            throw new IllegalArgumentException("The first argument of " + reference.name() +
                                               " must be a simple feature, not " + arg0);
        }

        // get dimension from second argument if present:
        if (arg1 != null) {
            if ((arg1 instanceof NameNode) ||
                (arg1 instanceof ReferenceNode ref1 && ref1.reference().isIdentifier()))
            {
                dimension = arg1.toString();
            } else  {
                throw new IllegalArgumentException("The second argument of " + reference.name() +
                                                   " must be a dimension name, not " + arg1);
            }
        }
        return dimension;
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
