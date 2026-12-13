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

import java.util.function.Supplier;

/**
 * Decides whether one MCP tool call may go on under a usage cap, and counts it if a cap counts calls.
 *
 * <p>The MCP plane's cap filter asks this for every call. An implementation either runs the call, by calling
 * {@code call.get()} once and returning what it returns, or refuses it, by returning its own response without
 * calling {@code call} at all. It may count the call around {@code call.get()}.
 *
 * <p>{@link #NONE} is the default where no cap is installed: every call goes on and nothing is counted.
 * An implementation must not throw onto the MCP request path for a reason of its own.
 */
@FunctionalInterface
public interface McpCallCap {

    /**
     * Runs or refuses one call.
     *
     * @param workspaceId the calling workspace, or null or blank for an anonymous call
     * @param serverId    the MCP server the call goes to, for logs
     * @param call        runs the rest of the chain and returns its response
     * @return the response of {@code call}, or the refusal
     */
    McpResponse apply(String workspaceId, String serverId, Supplier<McpResponse> call);

    /** No cap: every call goes on, and nothing is counted. */
    McpCallCap NONE = (workspaceId, serverId, call) -> call.get();
}
