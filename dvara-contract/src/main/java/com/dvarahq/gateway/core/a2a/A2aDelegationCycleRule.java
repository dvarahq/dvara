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
 * What counts as a cycle in a delegation chain, setting {@code a2a.delegation.cycle-rule}.
 */
public enum A2aDelegationCycleRule {

    /** Any repeat of an agent refuses the hop: {@code budget -> planner} is refused once {@code planner} is in the chain. */
    AGENT("agent"),
    /**
     * Only a repeat of the same agent <b>and</b> skill refuses the hop: {@code planner::itinerary} after
     * {@code planner::plan} is allowed, a second {@code budget::price} is not. The default: a repeat of the same job is
     * almost always a bug, while asking one agent for two different things can be legal.
     */
    AGENT_SKILL("agent-skill");

    private final String value;

    A2aDelegationCycleRule(String value) {
        this.value = value;
    }

    /** The value as the setting spells it. */
    public String value() {
        return value;
    }

    /**
     * Parses a setting value, case-insensitively; {@code agent_skill} is read as {@code agent-skill}. An unknown value
     * is refused rather than read as the default.
     *
     * @throws IllegalArgumentException for an unknown value
     */
    public static A2aDelegationCycleRule parse(String value) {
        if (value != null) {
            String v = value.trim().replace('_', '-');
            for (A2aDelegationCycleRule rule : values()) {
                if (rule.value.equalsIgnoreCase(v)) {
                    return rule;
                }
            }
        }
        throw new IllegalArgumentException(
                "a2a.delegation.cycle-rule must be agent or agent-skill, not '" + value + "'");
    }
}
