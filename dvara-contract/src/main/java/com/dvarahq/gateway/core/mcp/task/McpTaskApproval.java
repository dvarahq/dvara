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

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The approval an MCP task runs under.
 *
 * <p>A {@code tools/call} that needed human approval, and was allowed, may be answered with a task. The approval then
 * covers that one task for its life, and nothing else. This is what the gateway binds to the task: it is sealed into
 * the task's id, kept in the task registry and written to the approval's own row.
 *
 * @param approvalId      the approval's event id ({@code mcp_approvals.event_id})
 * @param decision        {@link #REVIEWER} when a reviewer approved the call, {@link #DEFAULT_ACTION} when the
 *                        workspace's default action let it through (the approval timed out, or no reviewer could be
 *                        reached)
 * @param argumentsHash   SHA-256 (hex) of the call's arguments, as the gate saw them ({@link #hashArguments})
 * @param expiresAtMillis when the approval stops covering the task; 0 until the task is created
 */
public record McpTaskApproval(String approvalId, String decision, String argumentsHash, long expiresAtMillis)
        implements Serializable {

    /** A reviewer approved the call. */
    public static final String REVIEWER = "approve";

    /** The workspace's default action ({@code approve}) let the call through: nobody decided. */
    public static final String DEFAULT_ACTION = "default";

    /** True when a reviewer approved the call, so the approval row must confirm the binding. */
    public boolean byReviewer() {
        return REVIEWER.equals(decision);
    }

    /** The same approval, ending at {@code millis}. */
    public McpTaskApproval endingAt(long millis) {
        return new McpTaskApproval(approvalId, decision, argumentsHash, millis);
    }

    /**
     * SHA-256 (hex) of a call's arguments, with every object's keys in order, so the same arguments always give the
     * same hash. {@code null} arguments hash as an empty object.
     */
    public static String hashArguments(Object arguments) {
        try {
            byte[] json = JsonMapper.instance().writeValueAsString(canonical(arguments == null ? Map.of() : arguments))
                    .getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        } catch (Exception e) {
            throw new IllegalStateException("Could not hash the call's arguments", e);
        }
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(String.valueOf(k), canonical(v)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            list.forEach(v -> out.add(canonical(v)));
            return out;
        }
        return value;
    }
}
