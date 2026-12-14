/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.gateway.core.a2a;

/**
 * A named set of delegation guard settings, setting {@code a2a.delegation.preset}.
 *
 * <p>{@code standard} leaves every setting as the workspace and the fleet set them: today's defaults. {@code hardened}
 * is the posture in which an agent cannot reset its chain by dropping it: an agent-bound key must send its chain
 * ({@code require-chain-for-agents: true}, whatever that key says), and any repeat of an agent is a cycle
 * ({@code cycle-rule: agent}). A key marked "may start chains" can still start
 * its agent's own work. The mode and {@code max-depth} stay as set, so a workspace can observe the preset first.
 */
public enum A2aDelegationPreset {

    /** The settings as set. The default. */
    STANDARD("standard"),
    /** Chains required from agents and the {@code agent} cycle rule. */
    HARDENED("hardened");

    private final String value;

    A2aDelegationPreset(String value) {
        this.value = value;
    }

    /** The value as the setting spells it. */
    public String value() {
        return value;
    }

    /**
     * Parses a setting value, case-insensitively. An unknown value is refused rather than read as the default.
     *
     * @throws IllegalArgumentException for an unknown value
     */
    public static A2aDelegationPreset parse(String value) {
        if (value != null) {
            String v = value.trim();
            for (A2aDelegationPreset preset : values()) {
                if (preset.value.equalsIgnoreCase(v)) {
                    return preset;
                }
            }
        }
        throw new IllegalArgumentException(
                "a2a.delegation.preset must be standard or hardened, not '" + value + "'");
    }
}
