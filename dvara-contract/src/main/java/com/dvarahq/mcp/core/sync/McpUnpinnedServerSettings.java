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
package com.dvarahq.mcp.core.sync;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The workspace key that refuses MCP servers that are not pinned (OWASP MCP04), and the rules every writer of it
 * applies. The gateway reads it before it starts or connects to a server, for a call, a tool list, a health probe or a
 * tool sync.
 *
 * <p>{@value #KEY}: {@code true} refuses every server of the workspace that is not pinned to what it runs: a STDIO
 * server with no pin for its command (a package with no exact version, an image named by a tag, a script or program no
 * gateway has pinned yet), and an HTTP server with no TLS key pin. {@code false} or unset runs them as before, with a
 * warning. Writers store {@code true} or no key. A stored value that is neither reads as on, so a value written by hand
 * that nobody can read never lets an unpinned server run.
 */
public final class McpUnpinnedServerSettings {

    public static final String KEY = "mcp.servers.refuse-unpinned";

    private static final List<String> ON = List.of("true", "yes", "on");
    private static final List<String> OFF = List.of("false", "no", "off");

    private McpUnpinnedServerSettings() {
    }

    /** Whether unpinned servers are refused for a workspace's settings ({@code Workspace.governanceSettings()}). */
    public static boolean enabled(Map<String, Object> settings) {
        if (settings == null) {
            return false;
        }
        Object value = settings.get(KEY);
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        String v = value.toString().trim().toLowerCase(Locale.ROOT);
        return !v.isEmpty() && !OFF.contains(v);
    }

    /**
     * The value in its stored form: {@code "true"} when on, null (no key) when off or blank. A value that is neither
     * is returned trimmed, for {@link #problems} to name.
     */
    public static String canonical(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean b) {
            return b ? "true" : null;
        }
        String v = value.toString().trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty() || OFF.contains(v)) {
            return null;
        }
        return ON.contains(v) ? "true" : value.toString().trim();
    }

    /** What is wrong with a value; empty when it may be saved. */
    public static List<String> problems(Object value) {
        if (value == null || value instanceof Boolean) {
            return List.of();
        }
        String v = value.toString().trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty() || ON.contains(v) || OFF.contains(v)) {
            return List.of();
        }
        String shown = value.toString().trim();
        return List.of(KEY + " must be 'true' or 'false', not '"
                + (shown.length() > 64 ? shown.substring(0, 64) + "…" : shown) + "'");
    }
}
