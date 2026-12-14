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
package com.dvarahq.a2a.core.delegation;

import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * The agent an API key acts as: its binding, honoured only when the agent is registered in the key's own
 * workspace and active. A binding to a deleted, suspended or disabled agent binds nothing, so the key keeps working as a
 * user's or an app's key.
 */
public class A2aCallerAgents {

    private static final Logger log = LoggerFactory.getLogger(A2aCallerAgents.class);

    /** No bindings. */
    public static final A2aCallerAgents NONE = new A2aCallerAgents(null, null);

    private final A2aApiKeyBindingRepository bindings;
    private final A2aAgentRepository agents;

    public A2aCallerAgents(A2aApiKeyBindingRepository bindings, A2aAgentRepository agents) {
        this.bindings = bindings;
        this.agents = agents;
    }

    /**
     * What a lookup found: the agent the key acts as, or none, and whether the binding could not be read. An
     * unreadable binding is not "no binding": the caller decides what to do with a key it cannot place.
     *
     * @param agent          the agent id, or null
     * @param failed         the binding or the agent could not be read
     * @param mayStartChains the key may start a chain of its own where agents must send theirs
     */
    public record Lookup(String agent, boolean failed, boolean mayStartChains) {

        static final Lookup NONE = new Lookup(null, false, false);

        public Lookup(String agent, boolean failed) {
            this(agent, failed, false);
        }
    }

    /**
     * @return the agent id the key acts as in {@code workspaceId}, or empty; empty too when the binding cannot be read
     */
    public Optional<String> boundAgent(String workspaceId, String apiKeyId) {
        return Optional.ofNullable(lookup(workspaceId, apiKeyId).agent());
    }

    /** The agent the key acts as in {@code workspaceId}, telling "none" from "could not be read". */
    public Lookup lookup(String workspaceId, String apiKeyId) {
        if (bindings == null || agents == null || workspaceId == null || apiKeyId == null) {
            return Lookup.NONE;
        }
        try {
            return bindings.findByApiKeyId(apiKeyId)
                    .filter(b -> workspaceId.equals(b.workspaceId()))
                    .filter(b -> agents.findByAgentIdAndWorkspaceId(b.agentId(), workspaceId)
                            .map(a -> a.getStatus() == A2aAgentStatus.ACTIVE).orElse(false))
                    .map(b -> new Lookup(b.agentId(), false, b.mayStartChains()))
                    .orElse(Lookup.NONE);
        } catch (RuntimeException e) {
            log.warn("Could not read the agent binding of API key {}: {}", apiKeyId, e.getMessage());
            return new Lookup(null, true);
        }
    }
}
