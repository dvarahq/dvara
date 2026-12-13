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
package com.dvarahq.mcp.core.input;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * What the gateway does with the input requests a server returns in a multi round-trip request (MCP 2026-07-28).
 * A tool server's request for a model call (sampling) is never relayed: relayed, the call would miss the LLM
 * plane's policy, PII scan, budget and audit. It is refused unless the workspace chose to have the gateway answer it
 * through the LLM plane; {@link Sampling} holds the fleet's bounds for that, and nothing here turns it on.
 */
@ConfigurationProperties("dvara.mcp-gateway.input-requests")
public class McpInputRequestProperties {

    /** What a workspace without its own setting does with a request of one type. */
    public enum Action {
        /** Relayed to the client, after the rest of the chain (the injection scan included) has seen it. */
        ALLOW,
        /** The whole result is refused with {@code MCP_INPUT_REQUEST_REFUSED}. */
        REFUSE;

        /** {@code allow} or {@code refuse}, any case; anything else is null. */
        public static Action parse(Object value) {
            if (value == null) {
                return null;
            }
            String s = String.valueOf(value).trim();
            if (s.equalsIgnoreCase("allow")) {
                return ALLOW;
            }
            if (s.equalsIgnoreCase("refuse") || s.equalsIgnoreCase("deny")) {
                return REFUSE;
            }
            return null;
        }
    }

    /** {@code elicitation/create}: a question the server puts to the user. Relayed by default; its text is scanned. */
    private Action elicitation = Action.ALLOW;

    /** {@code roots/list}: the client's filesystem roots, disclosed to the server. Refused by default. */
    private Action roots = Action.REFUSE;

    /** The largest {@code requestState}, in UTF-8 bytes, relayed either way. Larger is refused. */
    private int maxRequestStateBytes = 16 * 1024;

    /** Bounds on the sampling the gateway answers itself, for workspaces that chose it. */
    private final Sampling sampling = new Sampling();

    public Sampling getSampling() {
        return sampling;
    }

    /**
     * The fleet's bounds on a sampling request the gateway answers through the LLM plane. There is no switch
     * here: a workspace opts in with its own setting {@code mcp.input_requests.sampling: gateway}.
     */
    public static class Sampling {

        /** The most tokens one model call may ask for. A larger {@code maxTokens} is lowered to this. */
        private int maxTokens = 4096;

        /** The most sampling round trips one tool call may take. One more is refused. */
        private int maxRounds = 3;

        /** The most model calls one tool call may make, over all its round trips. */
        private int maxModelCalls = 8;

        /**
         * Where the LLM plane is, for the gateway's own call to {@code /v1/chat/completions}. Empty: this gateway, on
         * {@code http://127.0.0.1} and its own port. Set it when the gateway serves only TLS.
         */
        private String llmBaseUrl = "";

        /** How long one model call may take. */
        private java.time.Duration timeout = java.time.Duration.ofSeconds(60);

        public int getMaxTokens() {
            return maxTokens;
        }

        public void setMaxTokens(int maxTokens) {
            this.maxTokens = maxTokens;
        }

        public int getMaxRounds() {
            return maxRounds;
        }

        public void setMaxRounds(int maxRounds) {
            this.maxRounds = maxRounds;
        }

        public int getMaxModelCalls() {
            return maxModelCalls;
        }

        public void setMaxModelCalls(int maxModelCalls) {
            this.maxModelCalls = maxModelCalls;
        }

        public String getLlmBaseUrl() {
            return llmBaseUrl;
        }

        public void setLlmBaseUrl(String llmBaseUrl) {
            this.llmBaseUrl = llmBaseUrl;
        }

        public java.time.Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(java.time.Duration timeout) {
            this.timeout = timeout;
        }
    }

    public Action getElicitation() {
        return elicitation;
    }

    public void setElicitation(Action elicitation) {
        this.elicitation = elicitation;
    }

    public Action getRoots() {
        return roots;
    }

    public void setRoots(Action roots) {
        this.roots = roots;
    }

    public int getMaxRequestStateBytes() {
        return maxRequestStateBytes;
    }

    public void setMaxRequestStateBytes(int maxRequestStateBytes) {
        this.maxRequestStateBytes = maxRequestStateBytes;
    }
}
