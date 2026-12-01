// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.config.provision;

import com.yahoo.component.Version;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A specification of a cluster - or group in a grouped cluster - to be run on a set of hosts.
 * This is a value object.
 *
 * @author bratseth
 */
public final class ClusterSpec {

    private final Type type;
    private final Id id;

    private final Capacity capacity;
    private final Version vespaVersion;
    private final boolean exclusive;
    private final Optional<DockerImage> dockerImageRepo;
    private final ZoneEndpoint zoneEndpoint;
    private final boolean stateful;
    private final List<SidecarSpec> sidecarsOrNull; // null if unknown
    private final List<AzName> availabilityZones;
    private final Optional<String> profile;
    private final CloudAccount cloudAccount;
    private final CloudResourceTags cloudResourceTags;
    private final ClusterInfo clusterInfo;

    private ClusterSpec(Type type, Id id, Capacity capacity, Version vespaVersion, boolean exclusive,
                        Optional<DockerImage> dockerImageRepo, ZoneEndpoint zoneEndpoint, boolean stateful,
                        List<SidecarSpec> sidecarsOrNull, List<AzName> availabilityZones, Optional<String> profile,
                        CloudAccount cloudAccount, CloudResourceTags cloudResourceTags, ClusterInfo clusterInfo) {
        if (dockerImageRepo.isPresent() && dockerImageRepo.get().tag().isPresent())
            throw new IllegalArgumentException("dockerImageRepo is not allowed to have a tag");
        if (type.isContent() && !stateful)
            throw new IllegalArgumentException("Cluster of type " + type + " must be stateful");
        if (cloudAccount.isUnspecified() && ! clusterInfo.hostTTL().isZero())
            throw new IllegalArgumentException("Cannot set hostTTL without a custom cloud account");

        this.type = type;
        this.id = id;
        this.capacity = capacity;
        this.vespaVersion = Objects.requireNonNull(vespaVersion, "vespaVersion cannot be null");
        this.exclusive = exclusive;
        this.dockerImageRepo = dockerImageRepo;
        this.zoneEndpoint = Objects.requireNonNull(zoneEndpoint);
        this.stateful = stateful;
        this.sidecarsOrNull = sidecarsOrNull;
        this.availabilityZones = availabilityZones.isEmpty() ? List.of(AzName.unspecified()) : availabilityZones;
        this.profile = profile;
        this.cloudAccount = Objects.requireNonNull(cloudAccount, "cloudAccount cannot be null");
        this.cloudResourceTags = Objects.requireNonNull(cloudResourceTags, "cloudResourceTags cannot be null");
        this.clusterInfo = Objects.requireNonNull(clusterInfo, "clusterInfo cannot be null");
    }

    public Type type() { return type; }

    public Id id() { return id; }

    public Capacity capacity() { return capacity; }

    /** Returns the docker image repository part of a docker image we want this cluster to run */
    public Optional<DockerImage> dockerImageRepo() { return dockerImageRepo; }

    /** Returns the docker image (repository + vespa version) we want this cluster to run */
    public Optional<String> dockerImage() { return dockerImageRepo.map(repo -> repo.withTag(vespaVersion).asString()); }

    /** Returns any additional zone endpoint settings for application container clusters. */
    public ZoneEndpoint zoneEndpoint() { return zoneEndpoint; }

    /** Returns the version of Vespa that we want this cluster to run */
    public Version vespaVersion() { return vespaVersion; }

    /**
     * Returns whether the physical hosts running the nodes of this application can
     * also run nodes of other applications. Using exclusive nodes for containers increases security and cost.
     */
    public boolean isExclusive() { return exclusive; }

    /** Returns whether this cluster has state */
    public boolean isStateful() { return stateful; }

    /** Returns the sidecars configured for this cluster */
    public List<SidecarSpec> sidecars() {
        // Sidecars are constructed with side-effects during the config model building.  In early provisioning
        // (before building), a ClusterSpec is therefore created w/o sidecars and passed to HostProvisioner.earlyPrepare().
        //
        // To ensure early provisioning stays exactly in sync the later HostProvisioner.prepare(), the sidecars
        // are cleared from the ClusterSpec before being passed to prepare(), and any access of sidecars() will
        // throw this exception.
        //
        // If sidecars are ever needed during prepare, one needs to figure out how to construct List<Sidecars>
        // in early provisioning w/o side-effects.
        if (sidecarsOrNull == null) throw new IllegalStateException("The sidecars of " + id + " have not yet been computed");

        return sidecarsOrNull;
    }

    /**
     * Returns the availability zones this cluster should run across.
     * This may contain the single unspecified AzName, but is never empty.
     */
    public List<AzName> availabilityZones() { return availabilityZones; }

    /** Returns a user-specified profile, which maps to hardware, templates, and other specifications depending on the vendor. */
    public Optional<String> profile() {
        return profile;
    }

    /** Returns the cloud account where this capacity is requested */
    public CloudAccount cloudAccount() { return cloudAccount; }

    /** Returns the cloud resource tags for this capacity */
    public CloudResourceTags cloudResourceTags() { return cloudResourceTags; }

    /** Returns the cluster info for this capacity */
    public ClusterInfo clusterInfo() { return clusterInfo; }

    public ClusterSpec with(CloudAccount account) {
        return new ClusterSpec(type, id, capacity, vespaVersion, exclusive, dockerImageRepo, zoneEndpoint,
                               stateful, sidecarsOrNull, availabilityZones, profile,
                               account, cloudResourceTags, clusterInfo);
    }

    public ClusterSpec withExclusivity(boolean exclusive) {
        return new ClusterSpec(type, id, capacity, vespaVersion, exclusive, dockerImageRepo, zoneEndpoint,
                               stateful, sidecarsOrNull, availabilityZones, profile,
                               cloudAccount, cloudResourceTags, clusterInfo);
    }

    public ClusterSpec withAvailabilityZones(List<AzName> availabilityZones) {
        return new ClusterSpec(type, id, capacity, vespaVersion, exclusive, dockerImageRepo, zoneEndpoint,
                               stateful, sidecarsOrNull, availabilityZones, profile,
                               cloudAccount, cloudResourceTags, clusterInfo);
    }

    public ClusterSpec withSidecars(List<SidecarSpec> sidecars) {
        return new ClusterSpec(type, id, capacity, vespaVersion, exclusive, dockerImageRepo, zoneEndpoint,
                               stateful, Objects.requireNonNull(sidecars), availabilityZones, profile,
                               cloudAccount, cloudResourceTags, clusterInfo);
    }

    /** Returns a copy of this with an unknown number of sidecars.  {@link #sidecars()} throws. */
    public ClusterSpec withSidecarsBeingUnknown() {
        return new ClusterSpec(type, id, capacity, vespaVersion, exclusive, dockerImageRepo, zoneEndpoint,
                               stateful, null, availabilityZones, profile,
                               cloudAccount, cloudResourceTags, clusterInfo);
    }

    /** Creates a ClusterSpec builder that builds this spec. */
    public Builder builder() {
        Builder b = new Builder(type, id, capacity, vespaVersion);
        b.exclusive(exclusive);
        b.dockerImageRepository(dockerImageRepo);
        b.loadBalancerSettings(zoneEndpoint);
        b.stateful(stateful);
        b.sidecars(sidecarsOrNull);
        b.availabilityZones(availabilityZones);
        b.profile(profile);
        b.cloudAccount(cloudAccount);
        b.cloudResourceTags(cloudResourceTags);
        b.clusterInfo(clusterInfo);
        return b;
    }

    public static Builder builder(Type type, Id id, Capacity capacity, Version vespaVersion) {
        return new Builder(type, id, capacity, vespaVersion);
    }

    @Override
    public String toString() {
        return type + " " + id;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ClusterSpec that = (ClusterSpec) o;
        return exclusive == that.exclusive &&
               stateful == that.stateful &&
               type == that.type &&
               id.equals(that.id) &&
               capacity.equals(that.capacity) &&
               vespaVersion.equals(that.vespaVersion) &&
               dockerImageRepo.equals(that.dockerImageRepo) &&
               zoneEndpoint.equals(that.zoneEndpoint) &&
               Objects.equals(sidecarsOrNull, that.sidecarsOrNull) &&
               availabilityZones.equals(that.availabilityZones) &&
               Objects.equals(profile, that.profile) &&
               cloudAccount.equals(that.cloudAccount) &&
               cloudResourceTags.equals(that.cloudResourceTags) &&
               clusterInfo.equals(that.clusterInfo);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, id, capacity, vespaVersion, exclusive, dockerImageRepo, zoneEndpoint,
                            stateful, sidecarsOrNull, availabilityZones, profile, cloudAccount, cloudResourceTags, clusterInfo);
    }

    /**
     * Returns whether this satisfies other for allocation purposes. Only considers cluster ID and type, other fields
     * are ignored.
     */
    public boolean satisfies(ClusterSpec other) {
        if ( ! other.id.equals(this.id)) return false; // ID mismatch
        return other.type.equals(this.type);
    }

    /** A cluster type */
    public enum Type {

        // These enum names are written to ZooKeeper - do not change
        admin,
        container,
        content;

        /** Returns whether this runs a content cluster */
        public boolean isContent() {
            return this == content;
        }

        /** Returns whether this runs a container cluster */
        public boolean isContainer() {
            return this == container;
        }

        public static Type from(String typeName) {
            return switch (typeName) {
                case "admin" -> admin;
                case "container" -> container;
                case "content" -> content;
                default -> throw new IllegalArgumentException("Illegal cluster type '" + typeName + "'");
            };
        }

    }

    public static final class Id {

        private final String id;

        public Id(String id) {
            this.id = Objects.requireNonNull(id, "Id cannot be null");
        }

        public static Id from(String id) {
            return new Id(id);
        }

        public String value() { return id; }

        @Override
        public String toString() { return "cluster '" + id + "'"; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            return ((Id)o).id.equals(this.id);
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }

    }

    public static class Builder {

        // Required
        private final Type type;
        private final Id id;
        private Capacity capacity;
        private Version vespaVersion;

        // Optional
        private Optional<DockerImage> dockerImageRepo = Optional.empty();
        private boolean exclusive = false;
        private ZoneEndpoint zoneEndpoint = ZoneEndpoint.defaultEndpoint;
        private boolean stateful;
        private List<SidecarSpec> sidecarsOrNull = List.of();
        private List<AzName> availabilityZones = List.of();
        private Optional<String> profile = Optional.empty();
        private CloudAccount cloudAccount = CloudAccount.unspecified();
        private CloudResourceTags cloudResourceTags = CloudResourceTags.empty();
        private ClusterInfo clusterInfo = ClusterInfo.empty();

        @SuppressWarnings("deprecation")
        private Builder(Type type, Id id, Capacity capacity, Version vespaVersion) {
            this.type = type;
            this.id = id;
            this.capacity = capacity;
            this.vespaVersion = vespaVersion;
            this.stateful = type.isContent(); // Default to true for content clusters

            // TODO: Remove these three lines after December 2026
            this.cloudAccount = capacity.cloudAccount();
            this.cloudResourceTags = capacity.cloudResourceTags();
            this.clusterInfo = capacity.clusterInfo();
        }

        @SuppressWarnings("deprecation")
        public Builder capacity(Capacity capacity) {
            // TODO: Remove this check after December 2026
            if ( ! capacity.cloudAccount().isUnspecified() &&
                 ! capacity.cloudResourceTags().isEmpty() &&
                 ! capacity.clusterInfo().isEmpty() &&
                 ! capacity.canFail())
                throw new IllegalArgumentException("Cannot set a capacity with deprecated settings");
            this.capacity = capacity;
            return this;
        }

        public Builder vespaVersion(Version vespaVersion) {
            this.vespaVersion = vespaVersion;
            return this;
        }

        public Builder vespaVersion(String vespaVersion) {
            this.vespaVersion = Version.fromString(vespaVersion);
            return this;
        }

        public Builder exclusive(boolean exclusive) {
            this.exclusive = exclusive;
            return this;
        }

        public Builder dockerImageRepository(Optional<DockerImage> dockerImageRepo) {
            this.dockerImageRepo = dockerImageRepo;
            return this;
        }

        public Builder loadBalancerSettings(ZoneEndpoint zoneEndpoint) {
            this.zoneEndpoint = zoneEndpoint;
            return this;
        }

        public Builder stateful(boolean stateful) {
            this.stateful = stateful;
            return this;
        }

        public Builder sidecars(List<SidecarSpec> sidecars) {
            this.sidecarsOrNull = sidecars;
            return this;
        }

        public Builder availabilityZones(List<AzName> availabilityZones) {
            this.availabilityZones = availabilityZones;
            return this;
        }

        public Builder profile(String profile) {
            this.profile = Optional.ofNullable(profile);
            return this;
        }

        public Builder profile(Optional<String> profile) {
            this.profile = profile;
            return this;
        }

        public Builder cloudAccount(CloudAccount cloudAccount) {
            this.cloudAccount = Objects.requireNonNull(cloudAccount, "cloudAccount cannot be null");
            return this;
        }

        public Builder cloudResourceTags(CloudResourceTags cloudResourceTags) {
            this.cloudResourceTags = Objects.requireNonNull(cloudResourceTags, "cloudResourceTags cannot be null");
            return this;
        }

        public Builder clusterInfo(ClusterInfo clusterInfo) {
            this.clusterInfo = Objects.requireNonNull(clusterInfo, "clusterInfo cannot be null");
            return this;
        }

        public ClusterSpec build() {
            Capacity capacity = this.capacity;
            return new ClusterSpec(type, id, capacity, vespaVersion, exclusive, dockerImageRepo, zoneEndpoint,
                                   stateful, sidecarsOrNull, availabilityZones, profile,
                                   cloudAccount, cloudResourceTags, clusterInfo);
        }

    }

}
