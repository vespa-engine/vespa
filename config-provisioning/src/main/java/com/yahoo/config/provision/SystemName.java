// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.config.provision;

import com.yahoo.text.Text;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Systems in hosted Vespa
 *
 * @author Martin Polden
 * @author hakon
 * @author bjorncs
 */
public enum SystemName {

    /** Yahoo Private Cloud CD */
    cd,

    /** Yahoo Private Cloud Production */
    main,

    /** Public Vespa Cloud Production */
    Public,

    /** Public Vespa Cloud CD */
    PublicCd,

    /**
     * MiniCloud: a personal Vespa Cloud system run by a developer in their own cloud account, like PublicCd but smaller.
     * Its value is being changed from "devcloud" to "mini": {@link #from(String)} already accepts both, see {@link #aliases()}.
     */
    Mini,

    /** Local development system */
    dev,

    /** Kubernetes Production */
    kubernetes,

    /** Kubernetes CD */
    kubernetesCd,

    /** Default system (for unit tests and non-hosted) */
    Default;

    public static SystemName defaultSystem() {
        return Default;
    }

    public static SystemName from(String value) {
        return Arrays.stream(values())
                .filter(systemName -> systemName.value().equals(value) || systemName.aliases().contains(value))
                .findAny()
                .orElseThrow(() -> new IllegalArgumentException(Text.format("'%s' is not a valid system", value)));
    }

    public String value() {
        return switch (this) {
            case dev -> "dev";
            case cd -> "cd";
            case main -> "main";
            case Public -> "public";
            case PublicCd -> "publiccd";
            case Mini -> "devcloud"; // TODO: Change to "mini" when all readers accept it, and move "devcloud" to aliases()
            case kubernetes -> "kubernetes";
            case kubernetesCd -> "kubernetescd";
            case Default -> "default";
        };
    }

    /**
     * Values accepted by {@link #from(String)} in addition to {@link #value()}. This lets a system be renamed without
     * breaking compatibility: first add the new name here, then, once all readers accept it, change {@link #value()}
     * and keep the old one here for as long as it may still be read.
     */
    private Set<String> aliases() {
        return switch (this) {
            case Mini -> Set.of("mini");
            default -> Set.of();
        };
    }

    /** Whether the system is similar to Public, e.g. PublicCd. */
    public boolean isPublicCloudLike() { return this == Public || this == PublicCd || this == Mini; }

    public boolean isYahooLike() { return this == main || this == cd; }

    public boolean isKubernetesLike() { return this == kubernetes || this == kubernetesCd; }

    public boolean isCdLike() { return this == cd || this == PublicCd || this == kubernetesCd || this == Mini; }

    public boolean isProductionLike() { return this == main || this == Public || this == kubernetes; }

    public boolean isHostedLike() { return this == main || this == cd || this == Public || this == PublicCd || this == Mini; }

    /** Whether this is a personal development system, see {@link #Mini}. */
    public boolean isMini() { return this == Mini; }

    public static Set<SystemName> all() { return EnumSet.allOf(SystemName.class); }

    public static Set<SystemName> allOf(Predicate<SystemName> predicate) {
        return Stream.of(values()).filter(predicate).collect(Collectors.toUnmodifiableSet());
    }

    /** Managed systems hosted by Vespa.ai */
    public static Set<SystemName> hostedVespa() { return EnumSet.of(main, cd, Public, PublicCd, Mini); }

}
