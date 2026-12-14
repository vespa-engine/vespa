// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema;

import com.google.common.collect.ImmutableMap;
import com.yahoo.searchlib.ranking.features.FeatureNames;
import com.yahoo.schema.expressiontransforms.OnnxModelTransformer;
import com.yahoo.schema.expressiontransforms.TokenTransformer;
import com.yahoo.schema.parser.LabeledFeatureArguments;
import com.yahoo.searchlib.rankingexpression.ExpressionFunction;
import com.yahoo.searchlib.rankingexpression.RankingExpression;
import com.yahoo.searchlib.rankingexpression.Reference;
import com.yahoo.searchlib.rankingexpression.evaluation.NamedStringValue;
import com.yahoo.searchlib.rankingexpression.evaluation.StringValue;
import com.yahoo.searchlib.rankingexpression.parser.ParseException;
import com.yahoo.searchlib.rankingexpression.rule.Arguments;
import com.yahoo.searchlib.rankingexpression.rule.ConstantNode;
import com.yahoo.searchlib.rankingexpression.rule.ExpressionNode;
import com.yahoo.searchlib.rankingexpression.rule.FunctionReferenceContext;
import com.yahoo.searchlib.rankingexpression.rule.NameNode;
import com.yahoo.searchlib.rankingexpression.rule.ReferenceNode;
import com.yahoo.tensor.TensorType;
import com.yahoo.tensor.evaluation.TypeContext;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * A context which only contains type information.
 * This returns empty tensor types (double) for unknown features which are not
 * query, attribute or constant features, as we do not have information about which such
 * features exist (but we know those that exist are doubles).
 *
 * This is not multithread safe.
 *
 * @author bratseth
 */
public class MapEvaluationTypeContext extends FunctionReferenceContext implements TypeContext<Reference> {

    /**
     * Features returning a tensor which must have arguments, so that a bare identifier with that name is not the
     * feature. Not matches_for_labels: it may have no arguments, so a bare matches_for_labels is that feature.
     */
    private static final Set<String> featuresRequiringArguments = Set.of("bm25_for_labels", "labeled");

    private final Optional<MapEvaluationTypeContext> parent;

    private final Map<Reference, TensorType> featureTypes = new HashMap<>();

    private final Map<Reference, TensorType> resolvedTypes = new HashMap<>();

    /** To avoid re-resolving diamond-shaped dependencies */
    private final Map<Reference, TensorType> globallyResolvedTypes;

    /** For invocation loop detection */
    private final Deque<Reference> currentResolutionCallStack;

    private final SortedSet<Reference> queryFeaturesNotDeclared;
    private boolean tensorsAreUsed;

    /** Names of the fields which can be used with elementwise(matches(field),...), or empty if unknown */
    private Optional<Set<String>> elementwiseMatchesFields = Optional.empty();

    MapEvaluationTypeContext(ImmutableMap<String, ExpressionFunction> functions, Map<Reference, TensorType> featureTypes) {
        super(functions);
        this.parent = Optional.empty();
        this.featureTypes.putAll(featureTypes);
        this.currentResolutionCallStack =  new ArrayDeque<>();
        this.queryFeaturesNotDeclared = new TreeSet<>();
        tensorsAreUsed = false;
        globallyResolvedTypes = new HashMap<>();
    }

    private MapEvaluationTypeContext(Map<String, ExpressionFunction> functions,
                                     Map<String, String> bindings,
                                     Optional<MapEvaluationTypeContext> parent,
                                     Map<Reference, TensorType> featureTypes,
                                     Deque<Reference> currentResolutionCallStack,
                                     SortedSet<Reference> queryFeaturesNotDeclared,
                                     boolean tensorsAreUsed,
                                     Map<Reference, TensorType> globallyResolvedTypes) {
        super(functions, bindings);
        this.parent = parent;
        this.featureTypes.putAll(featureTypes);
        this.currentResolutionCallStack = currentResolutionCallStack;
        this.queryFeaturesNotDeclared = queryFeaturesNotDeclared;
        this.tensorsAreUsed = tensorsAreUsed;
        this.globallyResolvedTypes = globallyResolvedTypes;
    }

    /** Sets the names of the (array of struct or map) fields which can be used with elementwise(matches(field),...) */
    public void setElementwiseMatchesFields(Set<String> fields) {
        this.elementwiseMatchesFields = Optional.of(Set.copyOf(fields));
    }

    public void setType(Reference reference, TensorType type) {
        featureTypes.put(reference, type);
        queryFeaturesNotDeclared.remove(reference);
    }

    public Map<Reference, TensorType> featureTypes() { return Collections.unmodifiableMap(featureTypes); }

    @Override
    public TensorType getType(String reference) {
        throw new UnsupportedOperationException("Not able to parse general references from string form");
    }

    public void forgetResolvedTypes() {
        resolvedTypes.clear();
    }

    private boolean referenceCanBeResolvedGlobally(Reference reference) {
        Optional<ExpressionFunction> function = functionInvocation(reference);
        return function.isPresent() && function.get().arguments().size() == 0;
        // are there other cases we would like to resolve globally?
    }

    @Override
    public TensorType getType(Reference reference) {
        // computeIfAbsent without concurrent modification due to resolve adding more resolved entries:
        boolean canBeResolvedGlobally = referenceCanBeResolvedGlobally(reference);

        TensorType resolvedType = resolvedTypes.get(reference);
        if (resolvedType == null && canBeResolvedGlobally) {
            resolvedType = globallyResolvedTypes.get(reference);
        }
        if (resolvedType != null) {
            return resolvedType;
        }

        resolvedType = resolveType(reference);
        if (resolvedType == null)
            return defaultTypeOf(reference); // Don't store fallback to default as we may know more later
        resolvedTypes.put(reference, resolvedType);
        if (resolvedType.rank() > 0)
            tensorsAreUsed = true;

        if (canBeResolvedGlobally) {
            globallyResolvedTypes.put(reference, resolvedType);
        }

        return resolvedType;
    }

    MapEvaluationTypeContext getParent(String forArgument, String boundTo) {
        return parent.orElseThrow(
            () -> new IllegalArgumentException("argument "+forArgument+" is bound to "+boundTo+" but there is no parent context"));
    }

    @Override
    public String resolveBinding(String name) {
        String bound = getBinding(name);
        if (bound == null) {
            return name;
        }
        return getParent(name, bound).resolveBinding(bound);
    }

    private TensorType resolveType(Reference reference) {
        if (currentResolutionCallStack.contains(reference))
            throw new IllegalArgumentException("Invocation loop: " +
                                               currentResolutionCallStack.stream().map(Reference::toString).collect(Collectors.joining(" -> ")) +
                                               " -> " + reference);
        // Bound to a function argument?
        Optional<String> binding = boundIdentifier(reference);
        if (binding.isPresent()) {
            try {
                // This is not pretty, but changing to bind expressions rather
                // than their string values requires deeper changes
                var expr = new RankingExpression(binding.get());
                return expr.type(getParent(reference.name(), binding.get()));
            } catch (ParseException e) {
                throw new IllegalArgumentException(e);
            }
        }

        try {
            currentResolutionCallStack.addLast(reference);

            // A reference to an attribute, query or constant feature?
            if (FeatureNames.isSimpleFeature(reference)) {
                String argument = reference.simpleArgument()
                        .orElse(reference.arguments().expressions().get(0).toString());
                // The argument may be a local identifier bound to the actual value
                String argumentBinding = resolveBinding(argument);
                reference = Reference.simple(reference.name(), argumentBinding);
                return featureTypes.get(reference);
            }

            // A reference to a function?
            Optional<ExpressionFunction> function = functionInvocation(reference);
            if (function.isPresent()) {
                var body = function.get().getBody();
                var child = this.withBindings(bind(function.get().arguments(), reference.arguments()));
                return body.type(child);
            }

            // A reference to an ONNX model?
            Optional<TensorType> onnxFeatureType = onnxFeatureType(reference);
            if (onnxFeatureType.isPresent()) {
                return onnxFeatureType.get();
            }

            // A reference to a feature for transformer token input?
            Optional<TensorType> transformerTokensFeatureType = transformerTokensFeatureType(reference);
            if (transformerTokensFeatureType.isPresent()) {
                return transformerTokensFeatureType.get();
            }

            // A reference to a feature which returns a tensor?
            Optional<TensorType> featureTensorType = tensorFeatureType(reference);
            if (featureTensorType.isPresent()) {
                return featureTensorType.get();
            }

            // A directly injected identifier? (Useful for stateless model evaluation)
            if (reference.isIdentifier() && featureTypes.containsKey(reference)) {
                return featureTypes.get(reference);
            }

            // the name of a constant feature?
            if (reference.isIdentifier()) {
                Reference asConst = FeatureNames.asConstantFeature(reference.name());
                if (featureTypes.containsKey(asConst)) {
                    return featureTypes.get(asConst);
                }
            }

            // A bare identifier with the name of a feature which requires arguments, and which is not a constant,
            // an input or a function: the arguments are missing. ReferenceNode.type() prefixes the message with
            // "<name> is invalid: ", so it does not repeat the name.
            if (reference.isIdentifier() && featuresRequiringArguments.contains(reference.name()))
                throw new IllegalArgumentException("not a constant, input or function, and as a feature it must have arguments");

            // We do not know what this is - since we do not have complete knowledge about the match features
            // in Java we must assume this is a match feature and return the double type - which is the type of
            // all match features
            return TensorType.empty;
        }
        finally {
            currentResolutionCallStack.removeLast();
        }
    }

    /**
     * Returns the default type for this simple feature, or null if it does not have a default
     */
    public TensorType defaultTypeOf(Reference reference) {
        if ( ! FeatureNames.isSimpleFeature(reference))
            throw new IllegalArgumentException("This can only be called for simple references, not " + reference);
        if (reference.name().equals("query")) { // we do not require all query features to be declared, only non-doubles
            queryFeaturesNotDeclared.add(reference);
            return TensorType.empty;
        }
        return null;
    }

    /**
     * Returns the binding if this reference is a simple identifier which is bound in this context.
     * Returns empty otherwise.
     */
    private Optional<String> boundIdentifier(Reference reference) {
        if ( ! reference.arguments().isEmpty()) return Optional.empty();
        if ( reference.output() != null) return Optional.empty();
        return Optional.ofNullable(getBinding(reference.name()));
    }

    private Optional<ExpressionFunction> functionInvocation(Reference reference) {
        if (reference.output() != null) return Optional.empty();
        ExpressionFunction function = getFunctions().get(reference.name());
        if (function == null) return Optional.empty();
        if (function.arguments().size() != reference.arguments().size()) return Optional.empty();
        return Optional.of(function);
    }

    private Optional<TensorType> onnxFeatureType(Reference reference) {
        if ( ! reference.name().equals("onnxModel") && ! reference.name().equals("onnx"))
            return Optional.empty();

        if ( ! featureTypes.containsKey(reference)) {
            String configOrFileName = reference.arguments().expressions().get(0).toString();

            // Look up standardized format as added in RankProfile
            String modelConfigName = OnnxModelTransformer.getModelConfigName(reference);
            String modelOutput = OnnxModelTransformer.getModelOutput(reference, null);

            reference = new Reference("onnx", new Arguments(new ReferenceNode(modelConfigName)), modelOutput);
            if ( ! featureTypes.containsKey(reference)) {
                throw new IllegalArgumentException("Missing onnx-model config for '" + configOrFileName + "'");
            }
        }

        return Optional.of(featureTypes.get(reference));
    }

    private Optional<TensorType> transformerTokensFeatureType(Reference reference) {
        if ( ! reference.name().equals("tokenTypeIds") &&
                ! reference.name().equals("tokenInputIds") &&
                ! reference.name().equals("tokenAttentionMask"))
            return Optional.empty();

        if ( ! (reference.arguments().size() > 1))
            throw new IllegalArgumentException(reference.name() + " must have at least 2 arguments");

        ExpressionNode size = reference.arguments().expressions().get(0);
        return Optional.of(TokenTransformer.createTensorType(reference.name(), size));
    }

    /**
     * The type of labeled(variant, name: value, ...): a mapped dimension for each of the named arguments
     * fields, elements, label and label.N, with the cell type given by the celltype argument (default float).
     */
    private static TensorType labeledFeatureType(Reference reference) {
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
        return builder.build();
    }

    /** The arguments of labeled: the variant, and the named arguments by name, in the order given */
    private record LabeledArguments(String variant, Map<String, String> named) {}

    /**
     * Returns the arguments of labeled(variant, name: value, ...), after checking their form: the output, the
     * variant (which must be given without quotes, although the backend would also accept it as a string), and
     * that the other arguments are distinct name: value pairs.
     */
    private static LabeledArguments labeledArguments(Reference reference) {
        requireOnlyOutput(reference, "out");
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

    /** Throws if the given feature reference has an output other than the given one, the only output of the feature */
    private static void requireOnlyOutput(Reference reference, String output) {
        if (reference.output() != null && ! reference.output().equals(output))
            throw new IllegalArgumentException(reference + " has no output '" + reference.output() +
                                               "': the only output of " + reference.name() + " is '" + output + "'");
    }

    private static ExpressionNode getArgExp(Reference reference, int idx) {
        if (reference.arguments().size() > idx) {
            return reference.arguments().expressions().get(idx);
        }
        return null;
    }

    /**
     * The features which may return (non-empty) tensor type are:
     * - tensorFromLabels
     * - tensorFromLabelsWithOffset
     * - tensorFromWeightedSet
     * - tensorFromStructs
     * - closest
     * - elementwise
     * - queryTermDocumentFrequency
     * - bm25_for_labels
     * - matches_for_labels
     * - labeled
     * This returns the type of those features if this is a reference to either of them, or empty otherwise.
     */
    private Optional<TensorType> tensorFeatureType(Reference reference) {
        if (reference.name().equals("queryTermDocumentFrequency")) {
            if (reference.arguments().size() != 1)
                throw new IllegalArgumentException(reference.name() + " must have one argument");
            return Optional.of(new TensorType.Builder(TensorType.Value.FLOAT).mapped("term").build());
        }
        // A bare identifier (no parentheses) with the name of this feature may be a constant or an
        // injected input: it is resolved by the lookups after this (and if they don't, it fails there)
        if (reference.name().equals("bm25_for_labels") && ! reference.isIdentifier()) {
            if (reference.arguments().size() != 1)
                throw new IllegalArgumentException(reference.name() + " must have one argument");
            requireOnlyOutput(reference, "score");
            return Optional.of(new TensorType.Builder(TensorType.Value.FLOAT).mapped("label").build());
        }
        if (reference.name().equals("matches_for_labels")) {
            if (reference.arguments().size() > 1)
                throw new IllegalArgumentException(reference.name() + " must have zero or one argument");
            requireOnlyOutput(reference, "out");
            return Optional.of(new TensorType.Builder(TensorType.Value.FLOAT).mapped("label").build());
        }
        // A bare identifier (no parentheses) named labeled may be a constant or an injected input:
        // it is resolved by the lookups after this (and if they don't, it fails there)
        if (reference.name().equals("labeled") && ! reference.isIdentifier()) {
            return Optional.of(labeledFeatureType(reference));
        }
        if ( ! reference.name().equals("tensorFromLabels") &&
             ! reference.name().equals("tensorFromLabelsWithOffset") &&
             ! reference.name().equals("tensorFromWeightedSet") &&
             ! reference.name().equals("tensorFromStructs") &&
             ! reference.name().equals("elementwise") &&
             ! reference.name().equals("closest"))
        {
            return Optional.empty();
        }
        ExpressionNode arg0 = getArgExp(reference, 0);
        ExpressionNode arg1 = getArgExp(reference, 1);
        ExpressionNode arg2 = getArgExp(reference, 2);
        ExpressionNode arg3 = getArgExp(reference, 3);

        if (reference.name().equals("closest")) {
            if (arg0 == null || reference.arguments().size() > 2)
                throw new IllegalArgumentException(reference.name() + " must have one or two arguments");
            // note: the second argument is the label of a NN operator, so not used here.
            if (arg0 instanceof ReferenceNode argRefNode) {
                var argRef = argRefNode.reference();
                if (argRef.isIdentifier()) {
                    var attrFeature = FeatureNames.asAttributeFeature(argRef.name());
                    TensorType attrTT = featureTypes.get(attrFeature);
                    if (attrTT != null && attrTT.rank() > 0) {
                        TensorType mapped = attrTT.mappedSubtype();
                        if (mapped.rank() > 0) {
                            return Optional.of(mapped);
                        } else {
                            throw new IllegalArgumentException("Unexpected tensor type " + attrTT + " for " + attrFeature + " used by " + reference);
                        }
                    }
                }
            }
            throw new IllegalArgumentException("The first argument of " + reference.name() +
                                               " must be the name of a tensor attribute, not " + arg0);
        }

        String dimension = null;
        var cellType = TensorType.Value.DOUBLE;

        if (reference.name().equals("elementwise")) {
            // arg1 is required to name the dimension
            if (arg1 == null || reference.arguments().size() > 3)
                throw new IllegalArgumentException(reference + " must have two or three arguments");
            if (arg2 != null) {
                cellType = TensorType.Value.fromId(arg2.toString());
            } else if (isElementwiseMatches(arg0)) {
                cellType = TensorType.Value.FLOAT;
            }
            validateElementwiseMatches(arg0);
        }
        if (reference.name().equals("tensorFromStructs")) {
            int numArgs = reference.arguments().size();
            if (numArgs < 4 || numArgs > 8) {
                throw new IllegalArgumentException(reference + " should have 4-8 arguments, not " + numArgs + ": (attribute(myarray), mykeyfield1[, ...[, mykeyfield5]], myvaluefield, celltype)");
            }
            if ( ! (arg0 instanceof ReferenceNode arg0ref && FeatureNames.isAttributeFeature(arg0ref.reference()))) {
                throw new IllegalArgumentException("Bad first argument of " + reference.name() +
                                                   " must be an attribute feature, not " + arg0);
            }
            int numKeys = numArgs - 3;
            cellType = TensorType.Value.fromId(String.valueOf(getArgExp(reference, numArgs - 1)));
            var builder = new TensorType.Builder(cellType);
            for (int i = 0; i < numKeys; i++) {
                builder.mapped(String.valueOf(getArgExp(reference, 1 + i)));
            }
            return Optional.of(builder.build());
        }
        if (reference.name().equals("tensorFromLabels") ||
            reference.name().equals("tensorFromWeightedSet") ||
            reference.name().equals("tensorFromLabelsWithOffset"))
        {
            if (arg0 instanceof ReferenceNode arg0ref && FeatureNames.isSimpleFeature(arg0ref.reference())) {
                if (arg1 == null) {
                    // default
                    dimension = arg0ref.reference().arguments().expressions().get(0).toString();
                }
            } else {
                throw new IllegalArgumentException("The first argument of " + reference.name() +
                                                   " must be a simple feature, not " + arg0);
            }
        }

        // fill dimension from second argument if present:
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

        if (reference.name().equals("tensorFromLabelsWithOffset")) {
            int numArgs = reference.arguments().size();
            if (numArgs != 3) {
                throw new IllegalArgumentException(reference + " must have 3 arguments, not " + numArgs + ": (attribute(myarray), label-dimension, offset-dimension)");
            }

            var builder = new TensorType.Builder(TensorType.Value.FLOAT);
            // the first dimension is already checked
            builder.mapped(dimension);
            if ((arg2 instanceof NameNode) || (arg2 instanceof ReferenceNode ref2 && ref2.reference().isIdentifier())) {
                  // it is safe to add a second dimension
                  builder.mapped(arg2.toString());
            } else  {
                  throw new IllegalArgumentException("The third argument of " + reference.name() +
                          " must be a dimension name, not " + arg2);
            }
            return Optional.of(builder.build());
        }

        if (dimension == null) {
            throw new IllegalArgumentException("Missing dimension name for " + reference.name());
        }

        // TODO: allow different cell types in more cases
        return Optional.of(new TensorType.Builder(cellType).mapped(dimension).build());
    }

    private static boolean isElementwiseMatches(ExpressionNode arg0) {
        return arg0 instanceof ReferenceNode arg0ref && arg0ref.reference().name().equals("matches");
    }

    /** Validates that elementwise(matches(field),...) refers to an array of struct or map field */
    private void validateElementwiseMatches(ExpressionNode arg0) {
        if ( ! isElementwiseMatches(arg0)) return;
        var matches = ((ReferenceNode)arg0).reference();
        if (matches.arguments().size() != 1 || matches.output() != null)
            throw new IllegalArgumentException("matches must have exactly one argument, naming " +
                                               "an array of struct or map field");
        if (elementwiseMatchesFields.isEmpty()) return;
        String fieldName = matches.arguments().expressions().get(0).toString();
        if ( ! elementwiseMatchesFields.get().contains(fieldName))
            throw new IllegalArgumentException("field '" + fieldName + "' is not an array of struct or map field");
    }

    /** Binds the given list of formal arguments to their actual values */
    private Map<String, String> bind(List<String> formalArguments,
                                     Arguments invocationArguments) {
        Map<String, String> bindings = new HashMap<>(formalArguments.size());
        for (int i = 0; i < formalArguments.size(); i++) {
            String identifier = invocationArguments.expressions().get(i).toString();
            bindings.put(formalArguments.get(i), identifier);
        }
        return bindings;
    }

    /**
     * Returns an unmodifiable view of the query features which was requested but for which we have no type info
     * (such that they default to TensorType.empty), shared between all instances of this
     * involved in resolving a particular rank profile.
     */
    public SortedSet<Reference> queryFeaturesNotDeclared() {
        return Collections.unmodifiableSortedSet(queryFeaturesNotDeclared);
    }

    /** Returns true if any feature across all instances involved in resolving this rank profile resolves to a tensor */
    public boolean tensorsAreUsed() { return tensorsAreUsed; }

    @Override
    public MapEvaluationTypeContext withBindings(Map<String, String> bindings) {
        var context = new MapEvaluationTypeContext(getFunctions(),
                                                   bindings,
                                                   Optional.of(this),
                                                   featureTypes,
                                                   currentResolutionCallStack,
                                                   queryFeaturesNotDeclared,
                                                   tensorsAreUsed,
                                                   globallyResolvedTypes);
        context.elementwiseMatchesFields = elementwiseMatchesFields;
        return context;
    }

}
