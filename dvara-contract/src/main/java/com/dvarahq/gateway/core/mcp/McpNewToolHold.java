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

import java.util.List;

/**
 * Holds a tool that a later tool sync finds on a server until someone approves it, where the server's workspace turns
 * the hold on ({@code mcp.tools.hold-new}).
 *
 * <p>There is no default that lets a new tool through. A build that holds new tools installs one implementation. Where
 * none is installed, the tool sync refuses a sync that finds a new tool on a server whose workspace turns the hold on:
 * the sync fails and the stored catalog stays as it was, so a tool the workspace wanted reviewed is never made usable
 * unreviewed.
 */
public interface McpNewToolHold {

    /**
     * Holds every tool in a freshly synced catalog that the stored catalog does not list, when the server's workspace
     * turns the hold on. {@code fresh} is changed in place (held tools are removed) and the server's held tools are set:
     * the caller stores both with the server.
     *
     * @return the names of the tools held by this sync, in the server's order; empty when none
     */
    List<String> holdNewTools(McpServer server, List<McpToolDefinition> fresh);
}
