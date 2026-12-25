// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.config.provision;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author hakonhall
 */
public class SystemNameTest {
    @Test
    void test() {
        for (SystemName name : SystemName.values()) {
            assertEquals(name, SystemName.from(name.value()));
        }
    }

    @Test
    void allOf() {
        assertEquals(Set.of(SystemName.cd, SystemName.PublicCd, SystemName.kubernetesCd, SystemName.Mini), SystemName.allOf(SystemName::isCdLike));
        assertEquals(Set.of(SystemName.PublicCd, SystemName.Public, SystemName.Mini), SystemName.allOf(SystemName::isPublicCloudLike));
        assertEquals(Set.of(SystemName.Mini), SystemName.allOf(SystemName::isMini));
    }

    @Test
    void mini() {
        assertEquals(SystemName.Mini, SystemName.from("devcloud"));
        assertEquals(SystemName.Mini, SystemName.from("mini"));
        assertEquals("devcloud", SystemName.Mini.value());
        assertEquals(false, SystemName.Mini.isProductionLike());
        assertEquals(true, SystemName.Mini.isHostedLike());
        assertEquals(true, SystemName.hostedVespa().contains(SystemName.Mini));
    }
}
