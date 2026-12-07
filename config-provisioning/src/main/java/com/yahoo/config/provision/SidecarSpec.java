package com.yahoo.config.provision;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * Sidecar container configuration.
 *
 * @param id Unique identifier of the sidecar in a specific node assigned by config-server or in a feature flag.
 *           Should be a positive integer from 0 to 99 inclusive. Used as part of a sidecar container name and hostname.
 * @param name User-defined sidecar name. Must be unique within a node.
 *             Used as a hostname inside the main container, e.g. `curl sidecar0:8000`.
 * @param image Image to use for the sidecar container.
 * @param resources Compute resources to use for the sidecar container.
 * @param volumeMounts List of paths in the sidecar container mounted as volumes from host and shared with the main container.
 * @param envs Environment variables to set in the sidecar container.
 * @param command Command to run in the sidecar container where the first element is the executable and the rest are arguments.
 * @param livenessProbe Health check to determine if the sidecar container is running correctly.
 * @param hasImageMirror Whether a mirrored copy of the image exists in a private registry.
 * @param shmSizeMiB Size of /dev/shm in the sidecar container in MiB, or empty for the container runtime's default.
 * @param memoryEstimateGiB Approximate memory use of the sidecar container in GiB, or empty if there is no estimate.
 *                          Unlike {@code resources.memoryGiB()}, it does not limit the sidecar container.
 *
 * @author glebashnik
 */
public record SidecarSpec(
        long id,
        String name,
        DockerImage image,
        SidecarResources resources,
        List<String> volumeMounts,
        Map<String, String> envs,
        List<String> command,
        Optional<SidecarProbe> livenessProbe,
        boolean hasImageMirror,
        OptionalInt shmSizeMiB,
        OptionalDouble memoryEstimateGiB) {

    public SidecarSpec {
        if (id < 0 || id > 99) { // This limit is due to hostname length restrictions.
            throw new IllegalArgumentException("Sidecar id must be from 0 to 99 inclusive");
        }
        Objects.requireNonNull(name);
        Objects.requireNonNull(image);
        Objects.requireNonNull(volumeMounts);
        Objects.requireNonNull(envs);
        Objects.requireNonNull(command);
        Objects.requireNonNull(shmSizeMiB);
        if (shmSizeMiB.isPresent() && shmSizeMiB.getAsInt() <= 0) {
            throw new IllegalArgumentException("Sidecar /dev/shm size must be positive, was " + shmSizeMiB.getAsInt() + " MiB");
        }
        Objects.requireNonNull(memoryEstimateGiB);
        if (memoryEstimateGiB.isPresent()
                && (memoryEstimateGiB.getAsDouble() < 0 || ! Double.isFinite(memoryEstimateGiB.getAsDouble()))) {
            throw new IllegalArgumentException(
                    "Sidecar memory estimate must be finite and non-negative, was " + memoryEstimateGiB.getAsDouble() + " GiB");
        }
    }

    public SidecarSpec(
            long id,
            String name,
            DockerImage image,
            SidecarResources resources,
            List<String> volumeMounts,
            Map<String, String> envs,
            List<String> command,
            Optional<SidecarProbe> livenessProbe,
            boolean hasImageMirror,
            OptionalInt shmSizeMiB) {
        this(id, name, image, resources, volumeMounts, envs, command, livenessProbe, hasImageMirror, shmSizeMiB,
             OptionalDouble.empty());
    }

    public SidecarSpec(
            long id,
            String name,
            DockerImage image,
            SidecarResources resources,
            List<String> volumeMounts,
            Map<String, String> envs,
            List<String> command,
            Optional<SidecarProbe> livenessProbe,
            boolean hasImageMirror) {
        this(id, name, image, resources, volumeMounts, envs, command, livenessProbe, hasImageMirror, OptionalInt.empty());
    }

    public SidecarSpec(
            long id,
            String name,
            DockerImage image,
            SidecarResources resources,
            List<String> volumeMounts,
            Map<String, String> envs,
            List<String> command) {
        this(id, name, image, resources, volumeMounts, envs, command, Optional.empty(), false);
    }

    public SidecarSpec(
            long id,
            String name,
            DockerImage image,
            SidecarResources resources,
            List<String> volumeMounts,
            Map<String, String> envs,
            List<String> command,
            Optional<SidecarProbe> livenessProbe) {
        this(id, name, image, resources, volumeMounts, envs, command, livenessProbe, false);
    }

    public boolean matchesByIdOrName(SidecarSpec other) {
        return id == other.id || name.equals(other.name);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static class Builder {
        private long id;
        private String name;
        private DockerImage image;
        private SidecarResources resources = new SidecarResources(0, 0, 0, false);
        private List<String> volumeMounts = List.of();
        private Map<String, String> envs = Map.of();
        private List<String> command = List.of();
        private Optional<SidecarProbe> livenessProbe = Optional.empty();
        private boolean hasImageMirror = false;
        private OptionalInt shmSizeMiB = OptionalInt.empty();
        private OptionalDouble memoryEstimateGiB = OptionalDouble.empty();

        public Builder() {}

        public Builder(SidecarSpec spec) {
            this.id = spec.id;
            this.name = spec.name;
            this.image = spec.image;
            this.resources = spec.resources;
            this.volumeMounts = spec.volumeMounts;
            this.envs = spec.envs;
            this.command = spec.command;
            this.livenessProbe = spec.livenessProbe;
            this.hasImageMirror = spec.hasImageMirror;
            this.shmSizeMiB = spec.shmSizeMiB;
            this.memoryEstimateGiB = spec.memoryEstimateGiB;
        }

        public Builder id(long id) {
            this.id = id;
            return this;
        }

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder image(DockerImage image) {
            this.image = image;
            return this;
        }

        public Builder resources(SidecarResources resources) {
            this.resources = resources;
            return this;
        }

        public Builder volumeMounts(List<String> volumeMounts) {
            this.volumeMounts = List.copyOf(volumeMounts);
            return this;
        }

        public Builder envs(Map<String, String> envs) {
            this.envs = Map.copyOf(envs);
            return this;
        }

        public Builder command(List<String> command) {
            this.command = List.copyOf(command);
            return this;
        }

        public Builder maxCpu(double maxCpu) {
            this.resources = resources.withMaxCpu(maxCpu);
            return this;
        }

        public Builder minCpu(double minCpu) {
            this.resources = resources.withMinCpu(minCpu);
            return this;
        }

        public Builder memoryGiB(double memoryGiB) {
            this.resources = resources.withMemoryGiB(memoryGiB);
            return this;
        }

        public Builder hasGpu(boolean hasGpu) {
            this.resources = resources.withGpu(hasGpu);
            return this;
        }

        public Builder livenessProbe(SidecarProbe livenessProbe) {
            this.livenessProbe = Optional.of(livenessProbe);
            return this;
        }

        public Builder hasImageMirror(boolean hasImageMirror) {
            this.hasImageMirror = hasImageMirror;
            return this;
        }

        public Builder shmSizeMiB(int shmSizeMiB) {
            this.shmSizeMiB = OptionalInt.of(shmSizeMiB);
            return this;
        }

        public Builder memoryEstimateGiB(double memoryEstimateGiB) {
            this.memoryEstimateGiB = OptionalDouble.of(memoryEstimateGiB);
            return this;
        }

        public Builder memoryEstimateGiB(OptionalDouble memoryEstimateGiB) {
            this.memoryEstimateGiB = memoryEstimateGiB;
            return this;
        }

        public SidecarSpec build() {
            return new SidecarSpec(
                    id, name, image, resources, volumeMounts, envs, command, livenessProbe, hasImageMirror, shmSizeMiB,
                    memoryEstimateGiB);
        }
    }
}
