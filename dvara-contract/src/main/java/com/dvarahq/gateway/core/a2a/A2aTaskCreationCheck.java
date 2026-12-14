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
package com.dvarahq.gateway.core.a2a;

/**
 * Repeated A2A task creation as a loop signal.
 *
 * <p>A2A v1.0 says a terminal task cannot restart: a refinement is a new task. So a caller stuck in a retry loop does
 * not look like a loop to the session's hop history: it may start a new session, or send no session id, each time.
 * This check judges each task a peer creates against the tasks the same caller created before, by target agent,
 * skill and a hash of the message parts, whatever session each came from. It is the check the MCP plane runs on
 * task creations, with the same history and the workspace's loop settings.
 *
 * <p>Polls are not creations: {@code tasks/get}, {@code tasks/resubscribe} and {@code tasks/cancel} are never judged
 * here, and a message that continues a task (it names a {@code taskId}) is not a creation either.
 */
public interface A2aTaskCreationCheck {

    /** {@code scope} in the {@code A2A_LOOP_DETECTED} record of a loop in one caller's task creations. */
    String SCOPE = "task_creation";

    /**
     * A loop found.
     *
     * @param loopType {@code repetition} or {@code cycle}
     * @param message  what was found, for the caller and the audit record
     * @param autoKill whether the workspace has auto-kill on: then the new task is cancelled and its session killed
     */
    record Loop(String loopType, String message, boolean autoKill) {
    }

    /**
     * Judges a task the peer has just created. {@code null} when there is no loop, or loop detection is off for the
     * workspace.
     *
     * @param workspaceId   the caller's workspace
     * @param caller        who created it: the API key, and the source agent when one is known
     * @param targetAgentId the agent that created the task
     * @param skill         the skill asked for, or null
     * @param messageHash   a hash of the message's parts
     */
    default Loop created(String workspaceId, String caller, String targetAgentId, String skill, String messageHash) {
        return created(workspaceId, null, caller, targetAgentId, skill, messageHash);
    }

    /**
     * As {@link #created(String, String, String, String, String)}, judged by the key's own loop-guard settings where
     * it has any, then the workspace's.
     *
     * @param apiKeyId the key the task was created with, or null for a caller with no key
     */
    Loop created(String workspaceId, String apiKeyId, String caller, String targetAgentId, String skill,
                 String messageHash);
}
