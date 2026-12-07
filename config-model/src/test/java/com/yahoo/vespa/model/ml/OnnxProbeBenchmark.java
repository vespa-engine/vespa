// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.ml;

import com.yahoo.config.model.application.provider.FilesApplicationPackage;
import com.yahoo.config.model.deploy.TestDeployState;
import com.yahoo.vespa.model.VespaModel;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Benchmarks building a model for an application with many rank profiles inheriting
 * many functions and ONNX models whose output types must be probed with 'vespa-analyze-onnx-model'.
 *
 * Run with:
 *   PATH=$PWD/src/test/cfg/application/onnx_probe/benchmark-bin:$PATH ONNX_PROBE_LOG=/tmp/probes.log \
 *     mvn test -Dtest=OnnxProbeBenchmark -Donnx.probe.benchmark=true
 *
 * The benchmark-bin directory has a stand-in for 'vespa-analyze-onnx-model' that sleeps for
 * ONNX_PROBE_SLEEP seconds (default 0.05) and fails, and logs each call to ONNX_PROBE_LOG, if set.
 * Size can be set with -Dprofiles=, -Dfunctions=, -Dmodels= and -Dbuilds=.
 *
 * @author hmusum
 */
public class OnnxProbeBenchmark {

    @TempDir
    Path appDir;

    @Test
    @Disabled
    void benchmark() throws Exception {
        int profiles = Integer.getInteger("profiles", 10);
        int functions = Integer.getInteger("functions", 50);
        int models = Integer.getInteger("models", 5);
        int builds = Integer.getInteger("builds", 3);

        writeApplication(profiles, functions, models);
        System.out.printf("Building model with %d child profiles, %d functions and %d ONNX models in base profile%n",
                          profiles, functions, models);

        buildModel(); // warmup
        for (int i = 0; i < builds; i++) {
            long probesBefore = probeCount();
            long start = System.nanoTime();
            buildModel();
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
            System.out.printf("Build %d: %d ms, %s probes%n", i + 1, elapsedMillis,
                              probesBefore < 0 ? "unknown" : String.valueOf(probeCount() - probesBefore));
        }
    }

    private void buildModel() throws Exception {
        new VespaModel(TestDeployState.create(FilesApplicationPackage.fromDir(appDir.toFile(), Map.of())));
    }

    /** Returns the number of probes logged by the stand-in binary, or -1 if not logging */
    private static long probeCount() throws IOException {
        String log = System.getenv("ONNX_PROBE_LOG");
        if (log == null) return -1;
        Path path = Path.of(log);
        return Files.exists(path) ? Files.readAllLines(path).size() : 0;
    }

    private void writeApplication(int profiles, int functions, int models) throws IOException {
        Files.createDirectories(appDir.resolve("schemas"));
        Files.createDirectories(appDir.resolve("files"));
        Files.copy(Path.of("src/test/cfg/application/onnx_probe/files/dynamic_model.onnx"),
                   appDir.resolve("files/dynamic_model.onnx"));
        Files.writeString(appDir.resolve("services.xml"), """
                <services version="1.0">
                  <content id="test" version="1.0">
                    <redundancy>1</redundancy>
                    <documents>
                      <document type="test" mode="index"/>
                    </documents>
                    <nodes count="1"/>
                  </content>
                </services>
                """);

        StringBuilder sd = new StringBuilder("""
                schema test {
                  document test {
                    field f type double {
                      indexing: attribute
                    }
                  }
                  rank-profile base {
                    function in1() {
                      expression: tensor<float>(d0[1],d1[2])(attribute(f))
                    }
                    function in2() {
                      expression: tensor<float>(d0[1],d1[2])(attribute(f) + 1)
                    }
                """);
        for (int m = 0; m < models; m++) {
            sd.append("""
                        onnx-model m%d {
                          file: files/dynamic_model.onnx
                          input input1: in1
                          input input2: in2
                          output out: out
                        }
                    """.formatted(m));
        }
        sd.append("    function f0() {\n      expression: attribute(f)\n    }\n");
        for (int i = 1; i < functions; i++)
            sd.append("    function f%d() {\n      expression: f%d + attribute(f) * %d\n    }\n".formatted(i, i - 1, i));
        sd.append("    first-phase {\n      expression: f%d\n    }\n  }\n".formatted(functions - 1));
        for (int p = 0; p < profiles; p++)
            sd.append("  rank-profile child%d inherits base {\n    first-phase {\n      expression: f%d + %d\n    }\n  }\n"
                              .formatted(p, functions - 1, p));
        sd.append("}\n");
        Files.writeString(appDir.resolve("schemas/test.sd"), sd.toString());
    }

}
