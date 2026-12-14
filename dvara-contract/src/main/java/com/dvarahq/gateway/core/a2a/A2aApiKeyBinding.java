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

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An API key's "acts as agent" binding: hops made with the key come from that agent, an A2A agent registered
 * in the key's own workspace.
 *
 * <p>Kept beside the key rather than on it: the key belongs to the open runtime, and the binding is an A2A plane
 * concept. Keyed by the key's id. A binding whose agent has been deleted or is no longer active binds nothing; the
 * key stays usable, and the key pages say so.
 *
 * @param apiKeyId       the key's id
 * @param workspaceId    the key's workspace, which is also the agent's
 * @param agentId        the agent's {@code agentId}
 * @param mayStartChains the key may start a new delegation chain of its own, with no chain, even where the
 *                       workspace requires agents to send theirs ({@code require-chain-for-agents}, the hardened
 *                       preset). How a bound agent starts its own work there. Exported only when true.
 * @param stale          set only on a GitOps export: {@code true} when the agent is deleted or not active, so
 *                       the binding binds nothing. An import skips such a binding with a warning. Never stored.
 */
public record A2aApiKeyBinding(String apiKeyId, String workspaceId, String agentId,
                               @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean mayStartChains,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Boolean stale) {

    public A2aApiKeyBinding(String apiKeyId, String workspaceId, String agentId) {
        this(apiKeyId, workspaceId, agentId, false, null);
    }

    public A2aApiKeyBinding(String apiKeyId, String workspaceId, String agentId, boolean mayStartChains) {
        this(apiKeyId, workspaceId, agentId, mayStartChains, null);
    }

    /** True when an export marked this binding {@linkplain #stale() stale}. */
    public boolean markedStale() {
        return Boolean.TRUE.equals(stale);
    }

    /** This binding marked stale. */
    public A2aApiKeyBinding asStale() {
        return new A2aApiKeyBinding(apiKeyId, workspaceId, agentId, mayStartChains, Boolean.TRUE);
    }
}
