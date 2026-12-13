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
package com.dvarahq.gateway.core.mcp.task;

import com.dvarahq.gateway.core.mcp.McpRequest;

/**
 * Loop detection across an MCP task's life, for the filter that runs the Tasks extension.
 *
 * <p>A session's loop history forgets a session after an hour idle, and has nothing to go on when a call has no
 * session id. A task can run for days, and an agent can re-create the same task from one session after another. So a
 * task's answers and a caller's task creations are judged in histories of their own ({@link McpTaskLoopHistory}),
 * with the workspace's loop settings.
 *
 * <p>Polls are not repeats: {@code tasks/get} is judged by nothing here, and is not part of a session's history either.
 */
public interface McpTaskLoopCheck {

    /** {@code scope} in the audit record of a loop in one task's answers. */
    String SCOPE_TASK = "task";
    /** {@code scope} in the audit record of a loop in one caller's task creations. */
    String SCOPE_CREATION = "task_creation";

    /**
     * A loop found.
     *
     * @param loopType {@code repetition}, {@code cycle} or {@code rate}
     * @param message  what was found, for the caller and the audit record
     * @param scope    {@link #SCOPE_TASK} or {@link #SCOPE_CREATION}
     * @param autoKill whether the workspace has auto-kill on: then the task is cancelled and its session killed
     */
    record Loop(String loopType, String message, String scope, boolean autoKill) {
    }

    /**
     * Judges a {@code tasks/update} by its answers ({@code inputResponses}), before it is sent. The request names the
     * task ({@code taskRef}). {@code null} when there is no loop, or loop detection is off for the workspace.
     */
    Loop update(McpRequest request);

    /**
     * Judges a task the server has just created, by the tool and the hash of its arguments, against the tasks the same
     * caller created before. {@code null} when there is no loop.
     *
     * @param owner         the caller that created it
     * @param argumentsHash the hash of the call's arguments ({@link McpTaskApproval#hashArguments})
     */
    Loop created(McpRequest request, String owner, String argumentsHash);
}
