// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation.change;

import com.yahoo.config.application.api.DeployLogger;
import com.yahoo.config.model.api.ConfigChangeAction;
import com.yahoo.text.Text;
import com.yahoo.vespa.model.Host;
import com.yahoo.vespa.model.application.validation.Validation.ChangeContext;
import com.yahoo.vespa.model.container.ApplicationContainer;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;
import com.yahoo.vespa.model.container.ml.LocalLLMModelSpec;
import com.yahoo.vespa.model.container.ml.MlModelRegistry;
import com.yahoo.vespa.model.container.ml.MlModelSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static com.yahoo.config.model.api.ConfigChangeRestartAction.ConfigChange.DEFER_UNTIL_RESTART;
import static com.yahoo.vespa.model.application.validation.JvmHeapSizeValidator.gbLimit;
import static com.yahoo.vespa.model.application.validation.JvmHeapSizeValidator.percentLimit;
import static java.util.logging.Level.FINE;
import static java.util.logging.Level.INFO;

/**
 * If machine learning models change in a way that requires restart of containers in
 * a container cluster this validator will make sure that restartOnDeploy is set for
 * configs for this cluster.
 *
 * @author hmusum
 * @author glebashnik
 */
public class RestartOnDeployForMlModelChangesValidator implements ChangeValidator {

    private static final Logger log = Logger.getLogger(RestartOnDeployForMlModelChangesValidator.class.getName());

    @Override
    public void validate(ChangeContext context) {
        if ( ! context.deployState().isHosted()) return;

        // Compare models used by each cluster and set restart on deploy for cluster if the estimated inference memory,
        // the model file or the model options have changed
        for (var cluster : context.model().getContainerClusters().values()) {
            var clusterInCurrentModel = context.previousModel().getContainerClusters().get(cluster.getName());
            if (clusterInCurrentModel == null) continue;

            var currentModels = modelCopiesById(clusterInCurrentModel);
            var nextModels = modelCopiesById(cluster);

            if (enoughMemoryToAvoidRestart(clusterInCurrentModel, cluster, context.deployState().getDeployLogger()))
                continue;

            log.log(FINE, Text.format("Validating %s, current models:%s, next models:%s", cluster, currentModels.keySet(), nextModels.keySet()));
            validateModelChanges(cluster, currentModels, nextModels).forEach(context::require);
            validateSetOfModels(cluster, currentModels, nextModels).forEach(context::require);
        }
    }

    private List<ConfigChangeAction> validateModelChanges(ApplicationContainerCluster cluster,
                                                          Map<String, ModelCopies> currentModels,
                                                          Map<String, ModelCopies> nextModels) {
        List<ConfigChangeAction> actions = new ArrayList<>();
        for (var nextModel : nextModels.values()) {
            if (! currentModels.containsKey(nextModel.id())) continue;

            modelChanged(nextModel, currentModels.get(nextModel.id())).ifPresent(change -> {
                String message = Text.format("Model '%s' has changed (%s), need to restart services in %s", nextModel.id(), change, cluster);
                setRestartOnDeployAndAddRestartAction(actions, cluster, message);
            });
        }
        return actions;
    }

    private List<ConfigChangeAction> validateSetOfModels(ApplicationContainerCluster cluster,
                                                         Map<String, ModelCopies> currentModels,
                                                         Map<String, ModelCopies> nextModels) {
        List<ConfigChangeAction> actions = new ArrayList<>();
        Set<String> currentModelIds = currentModels.keySet();
        Set<String> nextModelIds = nextModels.keySet();
        log.log(FINE, Text.format("Checking if model set has changed (%s) -> (%s)", currentModelIds, nextModelIds));
        if (! currentModelIds.equals(nextModelIds)) {
            String message = Text.format("Model set has changed from %s to %s, need to restart services in %s", currentModelIds, nextModelIds, cluster);
            setRestartOnDeployAndAddRestartAction(actions, cluster, message);
        }
        return actions;
    }

    private Optional<String> modelChanged(ModelCopies a, ModelCopies b) {
        log.log(FINE, Text.format("Checking if model %s has changed", a.id()));
        if (a.estimatedInferenceMemoryInBytes() != b.estimatedInferenceMemoryInBytes()) return Optional.of("estimated inference memory");
        if (! a.fileIdentities().equals(b.fileIdentities())) return Optional.of("model file");
        if (! a.specIdentities().equals(b.specIdentities())) return Optional.of("model option(s)");
        return Optional.empty();
    }

    private static Map<String, ModelCopies> modelCopiesById(ApplicationContainerCluster cluster) {
        if ( ! cluster.usesMlModelRegistry()) {
            return cluster.onnxModelCostCalculator().models().values().stream()
                          .map(model -> new ModelCopies(model.modelId(), model.estimatedCost(), Set.of(List.of(Long.toString(model.hash()))),
                                                        Set.of(model.onnxModelOptions())))
                          .collect(Collectors.toMap(ModelCopies::id, model -> model));
        }
        // Changes of {@code LocalLLM} models are left to {@code RestartOnDeployForLocalLLMValidator}.
        var registry = cluster.mlModelRegistry();
        var copiesById = registry.specsOfLoadedCopies().stream()
                                 .filter(spec -> ! (spec instanceof LocalLLMModelSpec))
                                 .collect(Collectors.groupingBy(MlModelSpec::redactedId));
        return copiesById.entrySet().stream()
                         .map(entry -> modelCopies(registry, entry.getKey(), entry.getValue()))
                         .collect(Collectors.toMap(ModelCopies::id, model -> model));
    }

    // A runtime may load several copies of a model, one for each component or for each set of options.
    private static ModelCopies modelCopies(MlModelRegistry registry, String id, List<MlModelSpec> copies) {
        return new ModelCopies(id,
                               copies.stream().mapToLong(registry::estimatedInferenceMemoryInBytes).sum(),
                               copies.stream().map(registry::fileIdentities).collect(Collectors.toSet()),
                               copies.stream().map(registry::specIdentity).collect(Collectors.toSet()));
    }

    private static void setRestartOnDeployAndAddRestartAction(List<ConfigChangeAction> actions, ApplicationContainerCluster cluster, String message) {
        log.log(INFO, message);
        actions.add(VespaRestartAction.ofCluster(cluster, message, DEFER_UNTIL_RESTART));
    }

    private static boolean enoughMemoryToAvoidRestart(ApplicationContainerCluster clusterInCurrentModel,
                                                      ApplicationContainerCluster cluster,
                                                      DeployLogger deployLogger) {
        List<ApplicationContainer> containers = cluster.getContainers();
        if (containers.isEmpty()) return true;

        double currentInferenceMemoryInGb = inferenceMemoryInGb(clusterInCurrentModel);
        double nextInferenceMemoryInGb = inferenceMemoryInGb(cluster);

        double totalMemory = containers.stream().mapToDouble(c -> c.getHostResource().realResources().memoryGiB()).min().orElseThrow();
        double memoryUsedByModels = currentInferenceMemoryInGb + nextInferenceMemoryInGb;
        double availableMemory = Math.max(0, totalMemory - Host.memoryOverheadGiB - memoryUsedByModels);

        var availableMemoryPercentage = cluster.heapSizePercentageOfAvailable();
        int memoryPercentage = (int) (availableMemory / totalMemory * availableMemoryPercentage);

        var prefix = Text.format("Validating memory usage of models for %s", cluster);
        if (memoryPercentage < percentLimit) {
            deployLogger.log(INFO, Text.format("%s, percentage of available memory too low (%d < %d) to avoid restart, consider a flavor with more memory to avoid this", prefix, memoryPercentage, percentLimit));
            return false;
        }

        if (availableMemory < gbLimit) {
            deployLogger.log(INFO, Text.format("%s, available memory too low (%.2f Gb < %.2f Gb) to avoid restart, consider a flavor with more memory to avoid this", prefix, availableMemory, gbLimit));
            return false;
        }

        log.log(FINE, Text.format("%s, enough available memory (%.2f Gb) to avoid restart (models use %.2f Gb)", prefix, availableMemory, memoryUsedByModels));
        return true;
    }

    private static double inferenceMemoryInGb(ApplicationContainerCluster cluster) {
        return (double) cluster.estimatedInferenceMemoryInBytes() / 1024 / 1024 / 1024;
    }

    /** The loaded copies of a model of a cluster, with the properties whose change may need a restart. */
    private record ModelCopies(String id, long estimatedInferenceMemoryInBytes, Set<List<String>> fileIdentities, Set<Record> specIdentities) {}

}
