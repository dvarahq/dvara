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
package com.dvarahq.a2a.core.runtime;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.runtime.A2aAgentRuntimeRules;
import com.dvarahq.gateway.core.a2a.runtime.A2aRuntimeType;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * The runtime adapters this gateway has, and whether it may use them. One per process.
 *
 * <p>A hop to a fronted agent is refused, with nothing sent, when the gateway does not front runtimes
 * ({@code a2a.runtimes.enabled}, off by default), when it has no adapter for the agent's runtime, or when the agent's
 * runtime setting breaks a rule ({@link A2aAgentRuntimeRules}). An A2A peer is never affected.</p>
 */
public final class A2aRuntimes {

    /** The code of a hop to a runtime agent while this gateway does not front runtimes. */
    public static final String DISABLED_CODE = "A2A_RUNTIME_DISABLED";
    /** The code of a hop to a runtime agent whose setting cannot be used. */
    public static final String CONFIG_INVALID_CODE = "A2A_RUNTIME_CONFIG_INVALID";
    /** The code of a stream or task call to a runtime agent: the first slice answers {@code message/send} only. */
    public static final String UNSUPPORTED_CODE = "A2A_UNSUPPORTED_OPERATION";
    /** The card field that marks a card as made by DVARA for a runtime agent, not published by the agent. */
    public static final String SYNTHESISED_KEY = "x-dvara-synthesised";
    /** The card field naming the runtime a synthesised card stands for. */
    public static final String RUNTIME_KEY = "x-dvara-runtime";

    /** Why a hop is refused; null fields never occur. */
    public record Refusal(String code, String message) {
    }

    private final boolean enabled;
    private final Map<A2aRuntimeType, A2aRuntimeAdapter> adapters = new EnumMap<>(A2aRuntimeType.class);

    public A2aRuntimes(boolean enabled, List<A2aRuntimeAdapter> adapters) {
        this.enabled = enabled;
        for (A2aRuntimeAdapter adapter : adapters) {
            if (this.adapters.putIfAbsent(adapter.type(), adapter) != null) {
                throw new IllegalStateException("Two A2A runtime adapters for " + adapter.type());
            }
        }
    }

    /** No runtime is fronted: the default when nothing is wired. */
    public static A2aRuntimes disabled() {
        return new A2aRuntimes(false, List.of());
    }

    /** The adapters this build ships, on or off. */
    public static A2aRuntimes standard(boolean enabled) {
        return new A2aRuntimes(enabled, List.of(new LangGraphRuntimeAdapter()));
    }

    public static A2aRuntimes orDisabled(A2aRuntimes runtimes) {
        return runtimes != null ? runtimes : disabled();
    }

    public boolean enabled() {
        return enabled;
    }

    /** Whether the agent is a runtime the gateway fronts, not an A2A peer. */
    public static boolean fronted(A2aAgent agent) {
        return A2aAgentRuntimeRules.fronted(agent);
    }

    /** Why a hop to this runtime agent must not be sent, or null when it may. Null for an A2A peer. */
    public Refusal refusal(A2aAgent agent) {
        if (!fronted(agent)) {
            return null;
        }
        if (!enabled) {
            return new Refusal(DISABLED_CODE, "Agent '" + agent.getAgentId() + "' runs on "
                    + agent.getRuntime().getType() + ", and this gateway does not front agent runtimes "
                    + "(a2a.runtimes.enabled is off)");
        }
        List<String> problems = A2aAgentRuntimeRules.problems(agent);
        if (!problems.isEmpty()) {
            return new Refusal(CONFIG_INVALID_CODE, "Agent '" + agent.getAgentId() + "' cannot be called: "
                    + String.join("; ", problems));
        }
        if (!adapters.containsKey(agent.getRuntime().getType())) {
            return new Refusal(CONFIG_INVALID_CODE, "Agent '" + agent.getAgentId() + "' runs on "
                    + agent.getRuntime().getType() + ", which this gateway has no adapter for");
        }
        return null;
    }

    /** The adapter for a runtime agent that {@link #refusal} let through. */
    public A2aRuntimeAdapter adapter(A2aAgent agent) {
        A2aRuntimeAdapter adapter = fronted(agent) ? adapters.get(agent.getRuntime().getType()) : null;
        if (adapter == null) {
            throw new IllegalStateException("No runtime adapter for agent " + (agent == null ? null : agent.getAgentId()));
        }
        return adapter;
    }

    /**
     * The message a stream or task call to a runtime agent is refused with. The synthesised card says
     * {@code streaming: false}, so a well-behaved caller does not ask.
     */
    public static String unsupported(A2aAgent agent, String operation) {
        return "Agent '" + agent.getAgentId() + "' runs on " + agent.getRuntime().getType()
                + " and is fronted by the gateway; it answers message/send only, not " + operation;
    }
}
