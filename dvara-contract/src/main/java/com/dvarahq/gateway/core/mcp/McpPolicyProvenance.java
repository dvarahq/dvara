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
package com.dvarahq.gateway.core.mcp;

import java.util.Map;

/**
 * The seam through which the MCP plane's policy step reads a session's provenance: the untrusted content a
 * session took in ({@code context.provenance}) and the model's proposal a {@code tools/call} carries out. The
 * paid build supplies it from the session marks and the tool call index (mcp-gateway-paid); the open default,
 * {@link #NONE}, adds nothing, so a rule on {@code context.provenance} reads empty and the live rules decide alone.
 */
public interface McpPolicyProvenance {

    /** No session provenance. */
    McpPolicyProvenance NONE = new McpPolicyProvenance() {
        @Override
        public void attributes(Map<String, Object> attributes, McpRequest request) {
        }

        @Override
        public Proposal proposal(McpRequest request) {
            return null;
        }
    };

    /** The policy attribute {@code context.provenance} reads. */
    String PROVENANCE_ATTRIBUTE = "dvara.provenance.context";

    /**
     * Adds the session's provenance to the policy attributes of a {@code tools/call}, under
     * {@link #PROVENANCE_ATTRIBUTE}. A failure adds nothing.
     */
    void attributes(Map<String, Object> attributes, McpRequest request);

    /**
     * The model's proposal this {@code tools/call} carries out, when an after-the-answer rule acted on it; null when
     * there is none or it cannot be read.
     */
    Proposal proposal(McpRequest request);

    /**
     * A proposal an after-the-answer rule matched.
     *
     * @param callId       the proposal's call id, recorded on the refusal
     * @param policyAction {@code DENY} or {@code REQUIRE_APPROVAL}; null when no rule acted
     * @param policyRule   {@code policy:<policy id>/<rule id>}
     */
    record Proposal(String callId, String policyAction, String policyRule) {
    }
}
