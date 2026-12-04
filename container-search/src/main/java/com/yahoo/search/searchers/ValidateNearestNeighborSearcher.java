// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

package com.yahoo.search.searchers;

import com.yahoo.component.chain.dependencies.Before;
import com.yahoo.prelude.query.Item;
import com.yahoo.prelude.query.NearestNeighborItem;
import com.yahoo.prelude.query.SparseTensorDotProductItem;
import com.yahoo.prelude.query.SparseTensorWandItem;
import com.yahoo.prelude.query.ToolBox;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.search.Searcher;
import com.yahoo.search.grouping.vespa.GroupingExecutor;
import com.yahoo.search.query.ranking.RankProperties;
import com.yahoo.search.result.ErrorMessage;
import com.yahoo.search.searchchain.Execution;
import com.yahoo.tensor.Tensor;
import com.yahoo.tensor.TensorType;
import com.yahoo.vespa.config.search.AttributesConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Validates any NearestNeighborItem, SparseTensorWandItem and SparseTensorDotProductItem query items.
 *
 * @author arnej
 */
@Before(GroupingExecutor.COMPONENT_NAME) // Must happen before query.prepare()
public class ValidateNearestNeighborSearcher extends Searcher {

    private final Map<String, List<TensorType>> validAttributes = new HashMap<>();

    public ValidateNearestNeighborSearcher(AttributesConfig attributesConfig) {
        for (AttributesConfig.Attribute a : attributesConfig.attribute()) {
            if (! validAttributes.containsKey(a.name())) {
                validAttributes.put(a.name(), new ArrayList<>());
            }
            if (a.datatype() == AttributesConfig.Attribute.Datatype.TENSOR) {
                TensorType tt = TensorType.fromSpec(a.tensortype());
                validAttributes.get(a.name()).add(tt);
            }
        }
    }

    @Override
    public Result search(Query query, Execution execution) {
        Optional<ErrorMessage> e = validate(query);
        return e.isEmpty() ? execution.search(query) : new Result(query, e.get());
    }

    private Optional<ErrorMessage> validate(Query query) {
        NNVisitor visitor = new NNVisitor(query.getRanking().getProperties(), validAttributes, query);
        ToolBox.visit(visitor, query.getModel().getQueryTree().getRoot());
        return visitor.errorMessage;
    }

    private static class NNVisitor extends ToolBox.QueryVisitor {

        public Optional<ErrorMessage> errorMessage = Optional.empty();

        private final Map<String, List<TensorType>> validAttributes;
        private final Query query;

        public NNVisitor(RankProperties rankProperties, Map<String, List<TensorType>> validAttributes, Query query) {
            this.validAttributes = validAttributes;
            this.query = query;
        }

        @Override
        public boolean visit(Item item) {
            String error = null;
            if (item instanceof NearestNeighborItem nnItem)
                error = validate(nnItem);
            else if (item instanceof SparseTensorWandItem wandItem)
                error = validate(wandItem);
            else if (item instanceof SparseTensorDotProductItem dotProductItem)
                error = validate(dotProductItem);
            if (error != null)
                errorMessage = Optional.of(ErrorMessage.createIllegalQuery(error));
            return true;
        }

        private static boolean isCompatible(TensorType fieldTensorType, TensorType queryTensorType) {
            // Precondition: isTensorTypeThatSupportsHnswIndex(fieldTensorType)
            var queryDimensions = queryTensorType.dimensions();
            if (queryDimensions.size() == 1) {
                var queryDimension = queryDimensions.get(0);
                var fieldDimensions = fieldTensorType.dimensions();
                for (var fieldDimension : fieldDimensions) {
                    if (fieldDimension.isIndexed()) {
                        return fieldDimension.equals(queryDimension);
                    }
                }
            }
            return false;
        }

        private static boolean badQueryTensorType(TensorType queryTensorType) {
            var queryDimensions = queryTensorType.dimensions();
            if (queryDimensions.size() != 1) {
                return true;
            }
            var dim = queryDimensions.get(0);
            return ! dim.isIndexed();
        }

        private static boolean isTensorTypeThatSupportsHnswIndex(TensorType tt) {
            var indexedSubtype = tt.indexedSubtype();
            return (indexedSubtype.rank() == 1 && indexedSubtype.hasOnlyIndexedBoundDimensions());
        }

        /** Returns an error message if this is invalid, or null if it is valid */
        private String validate(NearestNeighborItem item) {
            if (item.getTargetHits() != null && item.getTotalTargetHits() != null)
                return item + " cannot have both targetHits and totalTargetHits set";

            if (item.getTargetHits() == null && item.getTotalTargetHits() == null)
                return item + " must have either targetHits or totalTargetHits set";

            if (item.getTargetHits() != null && item.getTargetHits() < 1)
                return item + " has invalid targetHits " + item.getTargetHits() + ": Must be >= 1";

            if (item.getTotalTargetHits() != null && item.getTotalTargetHits() < 1)
                return item + " has invalid totalTargetHits " + item.getTotalTargetHits() + ": Must be >= 1";

            if (item.getTotalTargetHits() != null && item.getMinTargetHits() != null
                && item.getTotalTargetHits() < item.getMinTargetHits())
                return item + " has invalid parameters: minTargetHits cannot be larger than totalTargetHits";

            String queryFeatureName = "query(" + item.getQueryTensorName() + ")";
            Optional<Tensor> queryTensor = query.getRanking().getFeatures().getTensor(queryFeatureName);
            if (queryTensor.isEmpty())
                return item + " requires a tensor rank feature named '" + queryFeatureName + "' but this is not present";

            if (badQueryTensorType(queryTensor.get().type()))
                return item + " tensor " + queryFeatureName + " must have exactly 1, indexed dimension, but was: " + queryTensor.get().type();

            if ( ! validAttributes.containsKey(item.getIndexName()))
                return item + " field is not an attribute";

            List<TensorType> allTensorTypes = validAttributes.get(item.getIndexName());
            for (TensorType fieldType : allTensorTypes) {
                if (isTensorTypeThatSupportsHnswIndex(fieldType) && isCompatible(fieldType, queryTensor.get().type())) {
                    return null;
                }
            }
            for (TensorType fieldType : allTensorTypes) {
                if (isTensorTypeThatSupportsHnswIndex(fieldType) && ! isCompatible(fieldType, queryTensor.get().type())) {
                    return item + " field type " + fieldType + " does not match query type " + queryTensor.get().type();
                }
            }
            for (TensorType fieldType : allTensorTypes) {
                if (! isTensorTypeThatSupportsHnswIndex(fieldType)) {
                    return item + " field type " + fieldType + " is not supported by nearest neighbor searcher";
                }
            }
            return item + " field is not a tensor";
        }

        private static boolean isSparseWithOneMappedDimension(TensorType tt) {
            return tt.dimensions().size() == 1 && tt.dimensions().get(0).isMapped();
        }

        /** Returns an error message if this is invalid, or null if it is valid */
        private String validate(SparseTensorWandItem item) {
            if (item.getTargetHits() != null && item.getTargetHits() < 1)
                return item + " has invalid targetHits " + item.getTargetHits() + ": Must be >= 1";

            if (item.getTotalTargetHits() != null && item.getTotalTargetHits() < 1)
                return item + " has invalid totalTargetHits " + item.getTotalTargetHits() + ": Must be >= 1";

            if ( ! Double.isFinite(item.getScoreThreshold()))
                return item + " has invalid scoreThreshold " + item.getScoreThreshold() + ": Must be a finite number";

            String queryFeatureName = "query(" + item.getQueryTensorName() + ")";
            Optional<Tensor> queryTensor = query.getRanking().getFeatures().getTensor(queryFeatureName);
            if (queryTensor.isEmpty())
                return item + " requires a tensor rank feature named '" + queryFeatureName + "' but this is not present";

            TensorType queryType = queryTensor.get().type();
            if ( ! isSparseWithOneMappedDimension(queryType))
                return item + " tensor " + queryFeatureName + " must have exactly 1, mapped dimension, but was: " + queryType;

            if ( ! validAttributes.containsKey(item.getIndexName()))
                return item + " field is not an attribute";

            List<TensorType> allTensorTypes = validAttributes.get(item.getIndexName());
            if (allTensorTypes.isEmpty())
                return item + " field is not a tensor";
            if (allTensorTypes.contains(queryType))
                return null;
            TensorType fieldType = allTensorTypes.stream()
                                                 .filter(NNVisitor::isSparseWithOneMappedDimension)
                                                 .findFirst()
                                                 .orElse(allTensorTypes.get(0));
            return item + " field type " + fieldType + " does not match query type " + queryType;
        }

        /** Returns an error message if this is invalid, or null if it is valid */
        private String validate(SparseTensorDotProductItem item) {
            if ( ! validAttributes.containsKey(item.getIndexName()))
                return item + " field is not an attribute";

            List<TensorType> allTensorTypes = validAttributes.get(item.getIndexName());
            if (allTensorTypes.isEmpty())
                return item + " field is not a tensor";
            if (allTensorTypes.stream().anyMatch(NNVisitor::isSparseWithOneMappedDimension))
                return null;
            return item + " field type " + allTensorTypes.get(0) + " is not a sparse tensor with exactly 1, mapped dimension";
        }

    }

}
