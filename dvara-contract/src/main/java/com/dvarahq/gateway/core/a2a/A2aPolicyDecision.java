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

import java.util.List;

/**
 * Result of A2A per-hop policy evaluation: may the source agent invoke this
 * skill on the target agent? The A2A plane's analogue of {@code PolicyDecision},
 * evaluated by {@link A2aPolicyEngine} against A2A-native rules (a separate
 * {@code a2a_policies} table — never the shared LLM/MCP policy set).
 *
 * <p>Carries an optional list of non-blocking {@link A2aPolicyWarning}s so a rule
 * can allow a hop while attaching soft advisories (the A2A analogue of the
 * WARN_AGENT path), consumed by the per-hop governance filter.</p>
 */
public record A2aPolicyDecision(boolean allowed, String reason, String policyId, String ruleId,
                                List<A2aPolicyWarning> warnings) {

    public static final A2aPolicyDecision ALLOW = new A2aPolicyDecision(true, null, null, null, List.of());

    public static A2aPolicyDecision deny(String reason) {
        return new A2aPolicyDecision(false, reason, null, null, List.of());
    }

    public static A2aPolicyDecision deny(String reason, String policyId, String ruleId) {
        return new A2aPolicyDecision(false, reason, policyId, ruleId, List.of());
    }

    public static A2aPolicyDecision allowWithWarnings(List<A2aPolicyWarning> warnings) {
        return new A2aPolicyDecision(true, null, null, null, warnings != null ? warnings : List.of());
    }

    public boolean hasWarnings() {
        return warnings != null && !warnings.isEmpty();
    }
}