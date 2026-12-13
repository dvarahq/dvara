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
package com.dvarahq.gateway.core.auth;

import java.util.Collection;
import java.util.List;

/**
 * Scopes narrowed to one tool or one agent: {@code mcp:call:<serverId>/<tool>} and
 * {@code a2a:send:<agentId>}. A credential (the caller's token, or the user's token sent on the user's behalf) that
 * carries any narrow scope of a kind may use only what those name: tools/call needs the matching
 * {@code mcp:call:<server>/<tool>}, tools/list shows only those tools, and a hop needs the matching
 * {@code a2a:send:<agent>}. A credential with none of that kind keeps the plain scope's meaning.
 */
public final class NarrowScopes {

    public static final String MCP_CALL_PREFIX = "mcp:call:";
    public static final String A2A_SEND_PREFIX = "a2a:send:";

    private NarrowScopes() {
    }

    /** Whether {@code scopes} name any narrow scope with {@code prefix}. */
    public static boolean narrows(Collection<String> scopes, String prefix) {
        return scopes != null && scopes.stream().anyMatch(s -> s != null && s.startsWith(prefix)
                && s.length() > prefix.length());
    }

    /** Whether {@code scopes} let a tools/call of {@code tool} on {@code serverId}: not narrowed, or the one named. */
    public static boolean allowsTool(Collection<String> scopes, String serverId, String tool) {
        return !narrows(scopes, MCP_CALL_PREFIX) || scopes.contains(MCP_CALL_PREFIX + serverId + "/" + tool);
    }

    /** Whether {@code scopes} let a hop to {@code agentId}: not narrowed, or the one named. */
    public static boolean allowsAgent(Collection<String> scopes, String agentId) {
        return !narrows(scopes, A2A_SEND_PREFIX) || scopes.contains(A2A_SEND_PREFIX + agentId);
    }

    /** As {@link #allowsTool}, for every credential of a call: each must allow it. */
    public static boolean allowsTool(List<? extends Collection<String>> credentials, String serverId, String tool) {
        return credentials.stream().allMatch(c -> allowsTool(c, serverId, tool));
    }

    /**
     * Whether {@code scopes} hold {@code plain} or, for {@code mcp:call} and {@code a2a:send}, a narrow form of it: the
     * operation-level check, before the tool or agent is known.
     */
    public static boolean holds(Collection<String> scopes, String plain) {
        if (scopes == null) {
            return false;
        }
        if (scopes.contains(plain)) {
            return true;
        }
        return ("mcp:call".equals(plain) && narrows(scopes, MCP_CALL_PREFIX))
                || ("a2a:send".equals(plain) && narrows(scopes, A2A_SEND_PREFIX));
    }
}
