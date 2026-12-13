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

import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.core.type.TypeReference;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the gateway knows about one MCP task, as the task registry holds it.
 *
 * <p>It never holds the server's own task id in clear: {@code handle} is the gateway's sealed id, which only a
 * gateway with the audit secret can open. In the cluster cache it is stored as JSON, a JDK string, so members of
 * different versions can read each other's records.
 *
 * @param workspaceId     the workspace the task belongs to
 * @param taskRef         the task's audit reference: a hash of the server and its task id, never the id
 * @param serverId        the MCP server that runs it
 * @param owner           the caller that created it ({@code key:<id>} or {@code oauth:<issuer> <subject>})
 * @param sessionId       the session it was created in, or {@code null}
 * @param toolName        the tool that was called, or {@code null}
 * @param handle          the gateway's sealed id for the task
 * @param status          the last status the gateway saw, or {@link #UNKNOWN}
 * @param createdAtMillis when the gateway first saw it
 * @param statusAtMillis  when the gateway saw {@code status} first
 * @param expiresAtMillis when its handle stops being honoured
 * @param calls           governed calls made on it: polls, updates, cancels, and the gateway's own polls
 * @param cancelReason    why the gateway cancelled it, or {@code null}
 * @param approvalId      the approval the task runs under, once the gateway has bound or checked it, or
 *                        {@code null}. A record made from a handle alone has none until the approval is checked again
 * @param approvalRevoked why that approval stopped covering the task, or {@code null} while it covers it
 */
public record McpTaskRecord(String workspaceId, String taskRef, String serverId, String owner, String sessionId,
                            String toolName, String handle, String status, long createdAtMillis, long statusAtMillis,
                            long expiresAtMillis, long calls, String cancelReason, String approvalId,
                            String approvalRevoked) implements Serializable {

    /** A record with no approval bound (the original shape). */
    public McpTaskRecord(String workspaceId, String taskRef, String serverId, String owner, String sessionId,
                         String toolName, String handle, String status, long createdAtMillis, long statusAtMillis,
                         long expiresAtMillis, long calls, String cancelReason) {
        this(workspaceId, taskRef, serverId, owner, sessionId, toolName, handle, status, createdAtMillis,
                statusAtMillis, expiresAtMillis, calls, cancelReason, null, null);
    }

    /** The status of a record made from a handle alone, after the registry lost it. */
    public static final String UNKNOWN = "unknown";

    /** The extension's terminal statuses: no later status follows them. */
    public static boolean terminal(String status) {
        return "completed".equals(status) || "failed".equals(status) || "cancelled".equals(status);
    }

    /** The registry key: workspace and task reference. */
    public String key() {
        return key(workspaceId, taskRef);
    }

    public static String key(String workspaceId, String taskRef) {
        return (workspaceId == null ? "" : workspaceId) + "/" + taskRef;
    }

    public McpTaskRecord withStatus(String newStatus, long atMillis) {
        return new McpTaskRecord(workspaceId, taskRef, serverId, owner, sessionId, toolName, handle, newStatus,
                createdAtMillis, atMillis, expiresAtMillis, calls, cancelReason, approvalId, approvalRevoked);
    }

    public McpTaskRecord withCalls(long newCalls) {
        return new McpTaskRecord(workspaceId, taskRef, serverId, owner, sessionId, toolName, handle, status,
                createdAtMillis, statusAtMillis, expiresAtMillis, newCalls, cancelReason, approvalId, approvalRevoked);
    }

    public McpTaskRecord withCancelReason(String reason) {
        return new McpTaskRecord(workspaceId, taskRef, serverId, owner, sessionId, toolName, handle, status,
                createdAtMillis, statusAtMillis, expiresAtMillis, calls, reason, approvalId, approvalRevoked);
    }

    /** The same record, bound to the approval {@code id}. */
    public McpTaskRecord withApproval(String id) {
        return new McpTaskRecord(workspaceId, taskRef, serverId, owner, sessionId, toolName, handle, status,
                createdAtMillis, statusAtMillis, expiresAtMillis, calls, cancelReason, id, approvalRevoked);
    }

    /** The same record, its approval revoked for {@code reason}. */
    public McpTaskRecord withApprovalRevoked(String reason) {
        return new McpTaskRecord(workspaceId, taskRef, serverId, owner, sessionId, toolName, handle, status,
                createdAtMillis, statusAtMillis, expiresAtMillis, calls, cancelReason, approvalId, reason);
    }

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    public String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("w", workspaceId);
        m.put("r", taskRef);
        m.put("s", serverId);
        m.put("o", owner);
        m.put("x", sessionId);
        m.put("n", toolName);
        m.put("h", handle);
        m.put("st", status);
        m.put("c", createdAtMillis);
        m.put("sa", statusAtMillis);
        m.put("e", expiresAtMillis);
        m.put("k", calls);
        m.put("cr", cancelReason);
        m.put("a", approvalId);
        m.put("ar", approvalRevoked);
        try {
            return JsonMapper.instance().writeValueAsString(m);
        } catch (Exception e) {
            throw new IllegalStateException("Could not write an MCP task record", e);
        }
    }

    /** The record in {@code json}, or {@code null} when it is not one. */
    public static McpTaskRecord fromJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> m = JsonMapper.instance().readValue(json, MAP);
            return new McpTaskRecord(str(m.get("w")), str(m.get("r")), str(m.get("s")), str(m.get("o")),
                    str(m.get("x")), str(m.get("n")), str(m.get("h")), str(m.get("st")), num(m.get("c")),
                    num(m.get("sa")), num(m.get("e")), num(m.get("k")), str(m.get("cr")), str(m.get("a")),
                    str(m.get("ar")));
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private static long num(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }
}
