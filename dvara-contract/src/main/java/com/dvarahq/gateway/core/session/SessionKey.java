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
package com.dvarahq.gateway.core.session;

/**
 * The key that names an agent session: its workspace and its id together.
 *
 * <p>A session id is chosen by the client ({@code X-Session-Id}), so two workspaces can use the same
 * one, by chance ({@code default}, {@code session-1}) or on purpose. Keyed by the id alone, one
 * workspace killing its session refused every other workspace's calls under that id. Every
 * store that keys sessions in memory, and the SESSION entries on the revocation deny-list, use this
 * key.
 *
 * <p>The workspace comes first and a workspace id never contains {@code /}, so the first {@code /}
 * always ends the workspace part, whatever the client put in its session id. A session with no
 * workspace is keyed under the empty string.
 */
public final class SessionKey {

    private SessionKey() {
    }

    public static String of(String workspaceId, String sessionId) {
        return (workspaceId == null ? "" : workspaceId) + "/" + sessionId;
    }

    /**
     * The key of an A2A session on the revocation deny-list: {@link #of} with {@code a2a:} in
     * front. A2A kills ride the SESSION entries with MCP kills, and the prefix keeps the two planes
     * apart, since an A2A session and an MCP session may share an id. A workspace id never contains
     * {@code :}, so no MCP key starts with it.
     *
     * <p>A prefix rather than an entry type of its own: a gateway that does not know a type cannot read
     * the list at all, so during an upgrade it would stop receiving every revocation. An unknown key is
     * just a key it never looks up.
     */
    public static String a2a(String workspaceId, String sessionId) {
        return A2A_PREFIX + of(workspaceId, sessionId);
    }

    /** What {@link #a2a} puts in front of an A2A session's key. */
    public static final String A2A_PREFIX = "a2a:";

    /**
     * The key of an MCP task cancelled from the control plane on the revocation deny-list: the workspace and the
     * task's {@code task_ref}, with {@code mcp-task:} in front. It rides the SESSION entries for the reason
     * {@link #a2a} does. No session key starts with it, so no session lookup ever matches it.
     */
    public static String mcpTask(String workspaceId, String taskRef) {
        return MCP_TASK_PREFIX + of(workspaceId, taskRef);
    }

    /** What {@link #mcpTask} puts in front of a cancelled task's key. */
    public static final String MCP_TASK_PREFIX = "mcp-task:";

    /**
     * The key of one revoked block of a signed A2A delegation chain ({@code DvaraDeleg}) on the revocation
     * deny-list: the workspace and the block's {@code jti}, with {@code a2a-deleg-jti:} in front. It rides the
     * SESSION entries for the reason {@link #a2a} does. A workspace id never contains {@code :}, so no session key
     * starts with it.
     */
    public static String a2aDelegationBlock(String workspaceId, String jti) {
        return A2A_DELEGATION_BLOCK_PREFIX + of(workspaceId, jti);
    }

    /** What {@link #a2aDelegationBlock} puts in front of a revoked block's key. */
    public static final String A2A_DELEGATION_BLOCK_PREFIX = "a2a-deleg-jti:";

    /**
     * The key of a revoked issuer of signed A2A delegation chains: the workspace and the issuer exactly as a
     * block's {@code iss} names it (a registry agent id, a SPIFFE ID or a WIMSE URI), with {@code a2a-deleg-iss:} in
     * front. The issuer may contain {@code /}; the first {@code /} still ends the workspace part.
     */
    public static String a2aDelegationIssuer(String workspaceId, String issuer) {
        return A2A_DELEGATION_ISSUER_PREFIX + of(workspaceId, issuer);
    }

    /** What {@link #a2aDelegationIssuer} puts in front of a revoked issuer's key. */
    public static final String A2A_DELEGATION_ISSUER_PREFIX = "a2a-deleg-iss:";

    /** True for a SESSION entry that names no session: a cancelled MCP task or a delegation revocation. */
    public static boolean namesNoSession(String key) {
        return key != null && (key.startsWith(MCP_TASK_PREFIX) || key.startsWith(A2A_DELEGATION_BLOCK_PREFIX)
                || key.startsWith(A2A_DELEGATION_ISSUER_PREFIX));
    }
}
