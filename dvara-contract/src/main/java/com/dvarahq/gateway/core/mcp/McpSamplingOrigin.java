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
 * The MCP server that asked for the model call an LLM-plane request is serving. The gateway answers a tool
 * server's sampling request with a real {@code POST /v1/chat/completions} on its own port. While that request
 * is served, its thread holds the origin here, and the audit enricher adds it to every event the request writes, so
 * the LLM plane's {@code GATEWAY_RESPONSE} record says the call came from that server.
 *
 * <p>Only the gateway can set it: the {@code /v1} filter sets it for a request that carries a ticket the sampling
 * executor issued for that one call, never from anything a caller can write, such as the request's
 * {@code metadata}.</p>
 *
 * @param workspaceId the caller's workspace; an event of another workspace is never marked
 * @param serverId    the MCP server that asked
 * @param operation   the MCP request it asked on: {@code tools/call}, {@code resources/read}, {@code prompts/get} or
 *                    {@code tasks/get}
 * @param toolName    the tool, on a tool call or a task; null otherwise
 * @param taskRef     the task's reference, on a task; null otherwise
 */
public record McpSamplingOrigin(String workspaceId, String serverId, String operation, String toolName,
                                String taskRef) {

    /** The value of the {@code origin} field on a marked event. */
    public static final String ORIGIN = "mcp_sampling";

    private static final ThreadLocal<McpSamplingOrigin> CURRENT = new ThreadLocal<>();

    /** The origin of the request this thread is serving, or null. */
    public static McpSamplingOrigin current() {
        return CURRENT.get();
    }

    /** Holds {@code origin} on this thread until the returned scope is closed. */
    public static Scope open(McpSamplingOrigin origin) {
        McpSamplingOrigin previous = CURRENT.get();
        CURRENT.set(origin);
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    /** Adds the origin's fields to an audit payload, keeping any field it already has. */
    public void putInto(Map<String, Object> payload) {
        payload.putIfAbsent("origin", ORIGIN);
        payload.putIfAbsent("mcp_server_id", serverId != null ? serverId : "");
        if (operation != null) {
            payload.putIfAbsent("mcp_operation", operation);
        }
        if (toolName != null) {
            payload.putIfAbsent("mcp_tool_name", toolName);
        }
        if (taskRef != null) {
            payload.putIfAbsent("mcp_task_ref", taskRef);
        }
    }

    /** Ends what {@link #open} began. */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
