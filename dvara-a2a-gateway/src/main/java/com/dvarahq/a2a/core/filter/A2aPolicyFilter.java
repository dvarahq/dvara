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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A2A filter (order 450) that evaluates per-hop policy: may the source agent invoke this skill
 * on the target agent? DENY rejects with {@code A2A_POLICY_DENIED} (403); WARN allows and stamps
 * {@code policyDecision=WARN}; an evaluation failure is <b>fail-closed</b> ({@code A2A_POLICY_ERROR},
 * 403) so a hop never slips through when policy can't be evaluated. Mirrors {@code McpPolicyFilter}.
 * It records the tamper-evident policy audit event.
 */
public class A2aPolicyFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aPolicyFilter.class);

    private final A2aPolicyEngine policyEngine;

    public A2aPolicyFilter(A2aPolicyEngine policyEngine) {
        this.policyEngine = policyEngine;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        A2aPolicyDecision decision;
        try {
            decision = policyEngine.evaluate(request);
        } catch (Exception e) {
            log.error("A2A policy evaluation failed for hop {}→{}: {}",
                    request.getSourceAgentId(), request.getTargetAgentId(), e.getMessage(), e);
            return A2aErrors.error(403, "A2A_POLICY_ERROR", "A2A policy evaluation failed");
        }

        if (!decision.allowed()) {
            log.warn("A2A hop denied by policy: source={} target={} skill={} reason={}",
                    request.getSourceAgentId(), request.getTargetAgentId(), request.getSkill(), decision.reason());
            request.setPolicyDecision("DENY");
            return A2aErrors.error(403, "A2A_POLICY_DENIED",
                    decision.reason() != null ? decision.reason() : "Hop denied by A2A policy");
        }

        request.setPolicyDecision(decision.hasWarnings() ? "WARN" : "ALLOW");
        return chain.doFilter(request);
    }

    @Override
    public int order() {
        return 450;
    }
}
