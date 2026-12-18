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

import com.dvarahq.gateway.core.mcp.McpRequest;

import java.util.List;
import java.util.Map;

/**
 * Makes the model call a tool server asked for with {@code sampling/createMessage}, through the LLM plane, as the
 * caller. The call must get everything an ordinary {@code /v1} call gets: authentication, the model allow-list,
 * policy, the PII scan, guardrails, the budget, a cost record and its audit event. {@link LoopbackSamplingExecutor} does
 * it by calling this gateway's own {@code /v1/chat/completions}.
 */
public interface McpSamplingExecutor {

    /**
     * One model call.
     *
     * @param request the MCP call the server answered; its caller's key, trace id and session id are used
     * @param call    the chat completion to make, already checked and bounded
     * @return what the LLM plane answered; never null
     */
    Outcome complete(McpRequest request, Call call);

    /**
     * A chat completion built from a sampling request.
     *
     * @param model       the workspace's sampling model, never the server's hints
     * @param messages    chat messages ({@code role}, {@code content} as text), the system prompt first when given
     * @param maxTokens   already lowered to the fleet's bound
     * @param temperature the server's, or null
     * @param stop        the server's {@code stopSequences}, or null
     * @param metadata    marks the call as server-originated: {@code dvara_origin}, {@code mcp_server_id},
     *                    {@code mcp_tool_name}
     * @param tools       the server's tools as chat-call tools, when the workspace allows tool use; empty otherwise
     * @param toolChoice  the chat call's {@code tool_choice}, or null
     */
    record Call(String model, List<Map<String, Object>> messages, int maxTokens, Double temperature,
                List<String> stop, Map<String, Object> metadata, List<Map<String, Object>> tools,
                String toolChoice) {

        /** A call with no tools. */
        public Call(String model, List<Map<String, Object>> messages, int maxTokens, Double temperature,
                    List<String> stop, Map<String, Object> metadata) {
            this(model, messages, maxTokens, temperature, stop, metadata, List.of(), null);
        }

        public Call {
            tools = tools != null ? tools : List.of();
        }
    }

    /**
     * What the LLM plane answered.
     *
     * @param status       its HTTP status, or 0 when it could not be reached
     * @param result       on success, the {@code CreateMessageResult} for the server: {@code role}, {@code content},
     *                     {@code model}, {@code stopReason}; null otherwise. When the model asked for tools,
     *                     {@code content} is a list of blocks holding its {@code tool_use} blocks and
     *                     {@code stopReason} is {@code toolUse}
     * @param errorCode    on failure, the LLM plane's error code (or the gateway's own when it could not be reached)
     * @param errorMessage on failure, its message
     * @param tokensTotal  the tokens the call used, when the answer says
     */
    record Outcome(int status, Map<String, Object> result, String errorCode, String errorMessage, Integer tokensTotal) {

        public boolean succeeded() {
            return result != null;
        }

        /** The model the LLM plane used, or null. */
        public String model() {
            return result != null && result.get("model") instanceof String m ? m : null;
        }

        static Outcome failed(int status, String errorCode, String errorMessage) {
            return new Outcome(status, null, errorCode, errorMessage, null);
        }
    }
}
