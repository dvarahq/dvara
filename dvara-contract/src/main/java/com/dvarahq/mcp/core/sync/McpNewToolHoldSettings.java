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
 * The workspace key that turns on the hold for new tools (OWASP MCP02), and the rules every writer of it applies. The
 * tool sync reads it too: where no new-tool hold is installed, a sync that finds a new tool on a server whose workspace
 * turns the hold on fails, so the tool is never made usable unreviewed.
 *
 * <p>{@value #KEY}: {@code true} holds a tool that a later sync finds on a server until someone approves it;
 * {@code false} or unset pins it and makes it usable at once, as before. Writers store {@code true} or no key. A stored
 * value that is neither reads as on, so a value written by hand that nobody can read never turns the hold off.
 */
public final class McpNewToolHoldSettings {

    public static final String KEY = "mcp.tools.hold-new";

    private static final List<String> ON = List.of("true", "yes", "on");
    private static final List<String> OFF = List.of("false", "no", "off");

    private McpNewToolHoldSettings() {
    }

    /** Whether the hold is on for a workspace's settings ({@code Workspace.governanceSettings()}); null is off. */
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
        return v.isEmpty() ? false : !OFF.contains(v);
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
