// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.telemetry.otel;

import ai.vespa.telemetry.TelemetryConfig;
import com.yahoo.component.Vtag;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.resources.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * @author onur
 */
class OtelTelemetryTest {

    @Test
    void builds_endpoint_from_hostname_file(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("host-hostname");
        Files.writeString(file, "host1.example.com\n");
        assertEquals("https://host1.example.com:4318/v1/traces", OtelTelemetry.resolveEndpoint(file));
    }

    @Test
    void returns_null_when_file_missing(@TempDir Path dir) {
        assertNull(OtelTelemetry.resolveEndpoint(dir.resolve("absent")));
    }

    @Test
    void returns_null_when_file_blank(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("host-hostname");
        Files.writeString(file, "  \n");
        assertNull(OtelTelemetry.resolveEndpoint(file));
    }

    @Test
    void resource_has_config_attributes_and_version_of_running_binary() {
        TelemetryConfig config = config()
                .resourceAttribute("service.name", "a1.i1.search-cluster")
                .build();
        Resource resource = OtelTelemetry.resource(config);
        assertEquals("a1.i1.search-cluster", resource.getAttribute(AttributeKey.stringKey("service.name")));
        assertEquals(Vtag.currentVersion.toFullString(), resource.getAttribute(AttributeKey.stringKey("service.version")));
    }

    @Test
    void version_of_running_binary_wins_over_service_version_from_config() {
        // Config models of older Vespa versions send the wanted Vespa version as service.version.
        TelemetryConfig config = config()
                .resourceAttribute("service.version", "1.2.3")
                .build();
        Resource resource = OtelTelemetry.resource(config);
        assertEquals(Vtag.currentVersion.toFullString(), resource.getAttribute(AttributeKey.stringKey("service.version")));
    }

    /** The config definition has no default values, so a test config must set every value. */
    private static TelemetryConfig.Builder config() {
        return new TelemetryConfig.Builder()
                .enabled(true)
                .samplingRatio(1.0)
                .endpointHostnameFile("var/vespa/host-hostname");
    }

}
