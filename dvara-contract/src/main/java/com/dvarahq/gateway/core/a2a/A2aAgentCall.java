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

import java.util.Map;

/**
 * A verified agent-call field: agent {@link #agentId} on runtime {@link #runtimeId}, in run {@link #runId},
 * calls agent {@link #targetAgentId} for the person {@link #subject} at {@link #ownerIssuer}. The calling runtime signs
 * the field ({@value #HEADER}) with the key of the certificate it enrolled with at the control plane; the person's own sign-in
 * never travels with it.
 *
 * @param workspaceId   the workspace the call belongs to ({@code ws})
 * @param runtimeId     the calling runtime, from its certificate ({@code iss} = {@code agents:<runtimeId>})
 * @param agentId       the calling agent ({@code agent})
 * @param runId         the calling run ({@code run})
 * @param targetAgentId the agent called ({@code tgt})
 * @param subject       the person the chain acts for, at their identity provider ({@code sub})
 * @param ownerIssuer   that identity provider ({@code owner_iss})
 * @param email         the person's email ({@code email}), or null
 * @param groups        the person's groups as the calling run recorded them ({@code groups}); empty when not sent
 * @param jti           the field's id ({@code jti}), used once
 */
public record A2aAgentCall(String workspaceId, String runtimeId, String agentId, String runId, String targetAgentId,
                           String subject, String ownerIssuer, String email, java.util.List<String> groups,
                           String jti) {

    /** The most values {@code groups} may hold; a field with more is malformed. */
    public static final int MAX_GROUPS = 50;

    /** The longest value in {@code groups}; a field with a longer one is malformed. */
    public static final int MAX_GROUP_LENGTH = 128;

    public A2aAgentCall {
        groups = groups == null ? java.util.List.of() : java.util.List.copyOf(groups);
    }

    /** The header the calling runtime sends the field in, and the gateway passes on unchanged to the called agent. */
    public static final String HEADER = "X-Dvara-Agent-Call";

    /** The field's {@code typ}: a run-owner field ({@code dvara-run-owner+jwt}) never passes as one. */
    public static final String TYPE = "dvara-agent-call+jwt";

    /** The field's {@code aud}. */
    public static final String AUDIENCE = "dvara-gateway";

    /** Puts the verified chain on an audit record: the run owner, the calling agent, run and runtime. */
    public void putInto(Map<String, Object> payload) {
        payload.put("agent_call_status", "verified");
        payload.put("calling_agent", agentId);
        payload.put("run_id", runId);
        payload.put("runtime_id", runtimeId);
        payload.put("run_owner", subject);
        payload.put("run_owner_issuer", ownerIssuer);
        if (email != null) {
            payload.put("run_owner_email", email);
        }
        payload.put("run_owner_groups", groups.size());   // how many, never the names
        payload.put("agent_call_jti", jti);
    }
}
