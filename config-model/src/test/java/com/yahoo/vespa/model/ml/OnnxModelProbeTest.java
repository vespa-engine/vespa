// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.ml;

import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.config.model.application.provider.FilesApplicationPackage;
import com.yahoo.io.IOUtils;
import com.yahoo.path.Path;
import com.yahoo.tensor.TensorType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class OnnxModelProbeTest {

    @Test
    void testProbedOutputTypes() throws IOException {

        Path appDir = Path.fromString("src/test/cfg/application/onnx_probe");
        Path storedAppDir = appDir.append("copy");
        try {
            FilesApplicationPackage app = FilesApplicationPackage.fromDir(appDir.toFile(), Map.of());
            Path modelPath = Path.fromString("files/dynamic_model.onnx");
            String output = "out";
            Map<String, TensorType> inputTypes = Map.of(
                    "input1", TensorType.fromSpec("tensor<float>(d0[1],d1[2])"),
                    "input2", TensorType.fromSpec("tensor<float>(d0[1],d1[2])"));
            TensorType expected = TensorType.fromSpec("tensor<float>(d0[1],d1[2],d2[2])");

            TensorType outputType = OnnxModelProbe.probeModel(app, modelPath, output, inputTypes, false);

            // if 'vespa-analyze-onnx-model' was unavailable, specifically cache expected type
            if (outputType.equals(TensorType.empty)) {
                OnnxModelProbe.writeProbedOutputType(app, modelPath, output, inputTypes, expected);
            } else {
                assertEquals(outputType, expected);
            }

            // Test loading from generated info
            storedAppDir.toFile().mkdirs();
            IOUtils.copyDirectory(appDir.append(ApplicationPackage.MODELS_GENERATED_DIR).toFile(),
                    storedAppDir.append(ApplicationPackage.MODELS_GENERATED_DIR).toFile());
            app = FilesApplicationPackage.fromDir(storedAppDir.toFile(), Map.of());
            outputType = OnnxModelProbe.probeModel(app, modelPath, output, inputTypes, false);
            assertEquals(outputType, expected);

        } finally {
            IOUtils.recursiveDeleteDir(appDir.append(ApplicationPackage.MODELS_GENERATED_DIR).toFile());
            IOUtils.recursiveDeleteDir(storedAppDir.toFile());
        }
    }

    @Test
    void testProbeResultsAreCached() {
        Path appDir = Path.fromString("src/test/cfg/application/onnx_probe");
        try {
            FilesApplicationPackage app = FilesApplicationPackage.fromDir(appDir.toFile(), Map.of());
            OnnxModelInfo modelInfo = OnnxModelInfo.load("files/dynamic_model.onnx", app, false);
            AtomicInteger probeCount = new AtomicInteger();
            TensorType probedType = TensorType.fromSpec("tensor<float>(d0[1],d1[2],d2[2])");
            modelInfo.setProber((a, path, output, inputs, landlock) -> {
                probeCount.incrementAndGet();
                // Simulate a failed probe for batch size 2
                return inputs.get("input1").dimensions().get(0).size().get() == 1 ? probedType : TensorType.empty;
            });

            Map<String, TensorType> inputTypes = Map.of(
                    "input1", TensorType.fromSpec("tensor<float>(d0[1],d1[2])"),
                    "input2", TensorType.fromSpec("tensor<float>(d0[1],d1[2])"));
            for (int i = 0; i < 3; i++)
                assertEquals(probedType, modelInfo.getTensorType("out", inputTypes));
            assertEquals(1, probeCount.get());

            // Failed (empty) probe results are also cached
            Map<String, TensorType> otherInputTypes = Map.of(
                    "input1", TensorType.fromSpec("tensor<float>(d0[2],d1[2])"),
                    "input2", TensorType.fromSpec("tensor<float>(d0[2],d1[2])"));
            TensorType fallbackType = modelInfo.getTensorType("out", otherInputTypes);
            assertEquals(fallbackType, modelInfo.getTensorType("out", otherInputTypes));
            assertEquals(2, probeCount.get());
        } finally {
            IOUtils.recursiveDeleteDir(appDir.append(ApplicationPackage.MODELS_GENERATED_DIR).toFile());
        }
    }

}
