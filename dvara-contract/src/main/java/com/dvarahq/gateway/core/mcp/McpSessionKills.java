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

import java.time.Duration;

/**
 * Which sessions are killed and which tasks are cancelled, for the MCP plane's task rules.
 *
 * <p>A session is a workspace and a session id. The task rules kill a session when a task's life shows a loop and
 * auto-kill is on, and they cancel a task whose session is killed or that an operator cancelled.
 *
 * <p>{@link #thisGatewayOnly()} is the default where nothing else is installed: it holds the kills this gateway made,
 * in memory, for {@link #DEFAULT_LIFETIME}, and knows of no cancel made anywhere else. Every method reads or writes
 * memory only; an implementation must not block or throw onto the MCP request path.
 */
public interface McpSessionKills {

    /** How long a kill holds in the default. */
    Duration DEFAULT_LIFETIME = Duration.ofHours(24);

    /** A kill made on this gateway. A null or blank session id is ignored. */
    void kill(String workspaceId, String sessionId);

    /** Whether this workspace's session is killed. False for a null or blank session id. */
    boolean isKilled(String workspaceId, String sessionId);

    /** Whether an operator cancelled this workspace's task, named by its reference. False for a null task. */
    boolean isTaskCancelled(String workspaceId, String taskRef);

    /** The kills this gateway made, held in memory for {@link #DEFAULT_LIFETIME}; no task is cancelled from outside. */
    static McpSessionKills thisGatewayOnly() {
        return new LocalMcpSessionKills(DEFAULT_LIFETIME, System::currentTimeMillis);
    }
}
