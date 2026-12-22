// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.application.validation;

import com.yahoo.text.Text;
import com.yahoo.vespa.model.application.validation.Validation.Context;
import com.yahoo.vespa.model.container.ApplicationContainerCluster;
import com.yahoo.vespa.model.container.ml.MlModelFile;

import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Validates that the container node flavour has enough resources to run the configured machine learning models.
 * Warns when the estimated inference memory, which reduces the heap size, uses a default size for model files of unknown size.
 * Also warns when the estimate leaves out memory, because the metadata of model files is unknown.
 *
 * @author bjorncs
 * @author glebashnik
 */
public class JvmHeapSizeValidator implements Validator {

    public static final int percentLimit = 15;
    public static final double gbLimit = 0.6;

    @Override
    public void validate(Context context) {
        if (!context.deployState().isHostedTenantApplication(context.model().getAdmin().getApplicationType())) return;

        context.model().getContainerClusters().forEach((clusterId, appCluster) -> {
            var mp = appCluster.getMemoryPercentage().orElse(null);
            if (mp == null) return;
            if (mp.asAbsoluteGb().isEmpty()) {
                context.deployState().getDeployLogger().log(Level.FINE, "Host resources unknown or percentage overridden with 'allocated-memory'");
                return;
            }
            warnOfModelFilesOfUnknownSize(context, clusterId, appCluster);
            warnOfModelFilesOfUnknownMetadata(context, clusterId, appCluster);
            long inferenceMemory = appCluster.estimatedInferenceMemoryInBytes();
            if (inferenceMemory > 0) {
                double availableMemoryGb = mp.asAbsoluteGb().getAsDouble();
                int percentageOfTotal = mp.ofContainerTotal().getAsInt();
                double inferenceMemoryGb = inferenceMemory / (1024D * 1024 * 1024);
                context.deployState().getDeployLogger().log(Level.FINE, () -> Text.format("JVM: %d%% (limit: %d%%), %.2fGB (limit: %.2fGB), inference memory: %.2fGB",
                        percentageOfTotal, percentLimit, availableMemoryGb, gbLimit, inferenceMemoryGb));
                if (percentageOfTotal < percentLimit) {
                    context.illegal(Text.format("Allocated percentage of memory of JVM in cluster '%s' is too low (%d%% < %d%%). " +
                                    "Estimated inference memory is %.2fGB. Either use a node flavor with more memory or use less expensive models. " +
                                    "You may override this validation by specifying 'allocated-memory' (https://docs.vespa.ai/en/performance/container-tuning.html#jvm-heap-size).",
                            clusterId, percentageOfTotal, percentLimit, inferenceMemoryGb));
                }
                if (availableMemoryGb < gbLimit) {
                    context.illegal(
                            Text.format("Allocated memory to JVM in cluster '%s' is too low (%.2fGB < %.2fGB). " +
                                    "Estimated inference memory is %.2fGB. Either use a node flavor with more memory or use less expensive models. " +
                                    "You may override this validation by specifying 'allocated-memory' (https://docs.vespa.ai/en/performance/container-tuning.html#jvm-heap-size).",
                                            clusterId, availableMemoryGb, gbLimit, inferenceMemoryGb));
                }
            }
        });
    }

    private static void warnOfModelFilesOfUnknownSize(Context context, String clusterId, ApplicationContainerCluster cluster) {
        if (cluster.getInferenceMemory().isPresent()) return;

        var registry = cluster.mlModelRegistry();
        var fileIds = fileIds(registry.specsOfLoadedCopies().stream().flatMap(spec -> registry.filesOfUnknownSize(spec).stream()));
        if (fileIds.isEmpty()) return;

        context.deployState().getDeployLogger().log(Level.WARNING, Text.format(
                "Vespa could not get the size of the model files %s in cluster '%s'. " +
                "The estimated inference memory uses a default size for each of them, which may be too small. " +
                "If the models need more memory, set <inference><memory> in the container cluster.",
                fileIds, clusterId));
    }

    private static void warnOfModelFilesOfUnknownMetadata(Context context, String clusterId, ApplicationContainerCluster cluster) {
        if (cluster.getInferenceMemory().isPresent()) return;

        var fileIds = fileIds(cluster.mlModelRegistry().specsOfLoadedCopies().stream().flatMap(spec -> spec.filesOfUnknownMetadata().stream()));
        if (fileIds.isEmpty()) return;

        context.deployState().getDeployLogger().log(Level.WARNING, Text.format(
                "Vespa could not read the metadata of the model files %s in cluster '%s'. " +
                "The estimated inference memory leaves out the memory which depends on the metadata, such as a KV cache, so it may be too small. " +
                "If the models need more memory, set <inference><memory> in the container cluster.",
                fileIds, clusterId));
    }

    private static String fileIds(Stream<MlModelFile> files) {
        return files.map(file -> "'" + file.redactedId() + "'").distinct().sorted().collect(Collectors.joining(", "));
    }
}
