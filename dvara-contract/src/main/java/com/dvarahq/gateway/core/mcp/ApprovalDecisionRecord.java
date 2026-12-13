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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Set;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ApprovalDecisionRecord {
    private String eventId;
    private String workspaceId;
    private String serverId;
    private String toolName;
    private String sessionId;
    private String action;
    /** Who resolved it — the Console/Portal user, or {@code system} for a timeout sweep. May be null for rows decided before that change. */
    private String decidedBy;
    /** the environment the call ran in, or null. Withdrawing needs the decide role there. */
    private String environmentId;
    private Set<String> matchedRules;
    private Instant requestedAt;
    private Instant resolvedAt;
    private long elapsedMs;

    /** the MCP task this approval was bound to, or null when it covers no task (a plain call uses it at once). */
    private String taskRef;

    /** when the approval stops covering its task. */
    private Instant taskExpiresAt;

    /** why its task binding was revoked ({@code admin}, {@code withdrawn}, ...), or null while it holds. */
    private String taskRevokedReason;

    /** {@link HeldCallKind#CHAT} for a chat call a policy rule held; null for an MCP tool call. */
    private String callKind;
    /** the model a held chat call asked for. */
    private String model;
    /** the policy whose rule held the chat call. */
    private String policyId;
    /** the rule that held the chat call. */
    private String ruleId;
    /** the size of the held chat call's request in bytes. */
    private Integer requestBytes;
    /** the API key that made the held chat call. */
    private String apiKeyId;

    /** whether this is a chat call a policy rule held, rather than an MCP tool call. Read from the kind. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isChatCall() {
        return HeldCallKind.CHAT.equals(callKind);
    }

    /**
     * whether the approval still covers a task at {@code now}, and so can be withdrawn: bound to a task, not
     * revoked, and not past its end. A plain call's approval is used the moment the call goes on, so it never is.
     */
    public boolean coversATask(Instant now) {
        return taskRef != null && taskRevokedReason == null && taskExpiresAt != null && now != null
                && taskExpiresAt.isAfter(now);
    }
}