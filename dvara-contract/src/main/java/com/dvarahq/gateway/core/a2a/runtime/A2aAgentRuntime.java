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
package com.dvarahq.gateway.core.a2a.runtime;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Set on an A2A agent that is not an A2A peer but an agent runtime the gateway fronts. Null on every A2A
 * peer. The agent's {@code endpointUrl} is the runtime's base URL, and its credential is sent the usual way for its
 * auth scheme (an {@code API_KEY} agent sends {@code X-API-Key}, which LangGraph reads).
 *
 * <p>Holds no secret. A runtime type this build does not know fails to read, so the gateway leaves the agent out
 * rather than call it some other way. The rules are in {@link A2aAgentRuntimeRules}.</p>
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class A2aAgentRuntime {

    /** Which runtime the agent runs on. */
    private A2aRuntimeType type;

    /**
     * The runtime's own name for the agent. For LangGraph, the assistant id or the graph name a run is created
     * for ({@code assistant_id}).
     */
    private String target;

    /** Text for the Agent Card the gateway makes for the agent, since the runtime publishes none. Optional. */
    private String description;

    /** Whether nothing is set. An empty setting is the same as none: the agent is an A2A peer. */
    @JsonIgnore
    public boolean isEmpty() {
        return type == null && blank(target) && blank(description);
    }

    static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
