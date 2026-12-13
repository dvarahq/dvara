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

import com.dvarahq.gateway.core.mcp.task.McpTaskApproval;

import java.time.Duration;

/**
 * Human approval of MCP tool calls, as the plane's task rules and its tool list ask for it.
 *
 * <p>There is no default. Where nothing is installed the plane has no approval step: no call is held, a task call is
 * not checked against an approval, and no listed tool is marked as held. A build that holds calls for a person
 * installs one implementation, next to the filter that holds them.
 */
public interface McpApprovals {

    /** What the approval store says about an approval bound to an MCP task. */
    enum TaskBindingCheck {
        /** The approval covers this task. */
        BOUND,
        /** It covered this task, and was revoked. */
        REVOKED,
        /** It does not cover this task: not found, another task, other arguments, not approved, or past its end. */
        NOT_BOUND,
        /** The store could not be asked. */
        UNAVAILABLE
    }

    /**
     * Whether the workspace's approval rules hold a call of this tool now. {@code server} is the tool's server with
     * its synced catalog, or null when it could not be read. Throws when the rules cannot be read.
     */
    boolean required(String workspaceId, String serverId, McpServer server, String toolName, String sessionId);

    /**
     * Binds the approval a {@code tools/call} was allowed under to the task the call created, in the approval store.
     * {@code true} when the store recorded it.
     */
    boolean bindTask(String workspaceId, String taskRef, McpTaskApproval approval);

    /**
     * Whether {@code approval} still covers the task {@code taskRef}, as the approval store says. Asked when the task
     * registry has lost the binding.
     */
    TaskBindingCheck checkTaskBinding(String workspaceId, String taskRef, McpTaskApproval approval);

    /** Marks the approval's binding to the task revoked in the approval store. Best effort; never throws. */
    void revokeTask(String workspaceId, String taskRef, McpTaskApproval approval, String reason);

    /** The longest an approval covers a task; null for the task rules' own default. */
    Duration taskMaxAge();
}
