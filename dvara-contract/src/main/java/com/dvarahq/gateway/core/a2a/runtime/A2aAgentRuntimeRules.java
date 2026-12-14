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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What a fronted runtime agent must be. The control plane's import and the gateway apply the same rules, so an agent
 * the gateway would refuse cannot be saved, and one that reaches the gateway anyway is refused before anything is
 * sent.
 */
public final class A2aAgentRuntimeRules {

    /** Longest target: LangGraph assistant ids are UUIDs and graph names are short. */
    public static final int MAX_TARGET = 200;
    /** Longest card description. */
    public static final int MAX_DESCRIPTION = 1000;

    /** A target is one token of printable characters: it goes into a request body, never into a URL. */
    private static final Pattern TARGET = Pattern.compile("[A-Za-z0-9._:/@-]+");

    private A2aAgentRuntimeRules() {
    }

    /** Whether the agent is a fronted runtime: it has a runtime setting that is not empty. */
    public static boolean fronted(A2aAgent agent) {
        return agent != null && agent.getRuntime() != null && !agent.getRuntime().isEmpty();
    }

    /** Every reason the agent's runtime setting cannot be used; empty when it can, or when it has none. */
    public static List<String> problems(A2aAgent agent) {
        List<String> problems = new ArrayList<>();
        if (!fronted(agent)) {
            return problems;
        }
        A2aAgentRuntime runtime = agent.getRuntime();
        if (runtime.getType() == null) {
            problems.add("runtime.type is required: the runtime the agent runs on (LANGGRAPH)");
        }
        String target = runtime.getTarget();
        if (A2aAgentRuntime.blank(target)) {
            problems.add("runtime.target is required: the runtime's name for the agent (for LangGraph, the "
                    + "assistant id or graph name)");
        } else if (target.length() > MAX_TARGET || !TARGET.matcher(target).matches()) {
            problems.add("runtime.target must be at most " + MAX_TARGET + " characters of letters, digits and . _ : / @ -");
        }
        if (runtime.getDescription() != null && runtime.getDescription().length() > MAX_DESCRIPTION) {
            problems.add("runtime.description must be at most " + MAX_DESCRIPTION + " characters");
        }
        // The runtime takes the gateway's credential, not the caller's: there is no token exchange to run against it.
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            problems.add("a runtime agent uses a stored credential; DELEGATED auth is not supported for runtimes");
        }
        // SigV4 is for AWS runtimes, which have no adapter yet. LangGraph takes an API key or a bearer token.
        if (agent.getAuthScheme() == A2aAuthScheme.AWS_SIGV4) {
            problems.add("auth scheme AWS_SIGV4 is not supported for a " + runtime.getType() + " runtime");
        }
        return problems;
    }
}
