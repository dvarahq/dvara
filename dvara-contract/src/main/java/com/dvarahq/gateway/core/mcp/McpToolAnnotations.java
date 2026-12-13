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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The four risk hints of an MCP tool's annotations, read as claims to be policed.
 *
 * <p>MCP calls {@code readOnlyHint}, {@code destructiveHint}, {@code idempotentHint} and {@code openWorldHint} hints,
 * not guarantees: a server says what it likes about its own tools, and a client cannot check. The gateway can. It
 * treats a hint as what the server claimed, never as a fact: a policy can deny or hold a call on a claim, a change to a
 * claim is held for an operator, and each call's audit record says what was claimed when it ran.
 *
 * <p>A hint the server did not declare takes the specification's default, which is the cautious reading:
 * not read-only, destructive, not idempotent, open-world.
 */
public final class McpToolAnnotations {

    public static final String READ_ONLY = "readOnlyHint";
    public static final String DESTRUCTIVE = "destructiveHint";
    public static final String IDEMPOTENT = "idempotentHint";
    public static final String OPEN_WORLD = "openWorldHint";

    /** The four hints, each with the specification's default when undeclared. */
    public static final Map<String, Boolean> DEFAULTS;

    static {
        Map<String, Boolean> defaults = new LinkedHashMap<>();
        defaults.put(READ_ONLY, false);
        defaults.put(DESTRUCTIVE, true);
        defaults.put(IDEMPOTENT, false);
        defaults.put(OPEN_WORLD, true);
        DEFAULTS = java.util.Collections.unmodifiableMap(defaults);
    }

    private McpToolAnnotations() {
    }

    /** The hints the server declared, as booleans; a hint it did not declare, or declared as a non-boolean, is absent. */
    public static Map<String, Boolean> declared(Map<String, Object> annotations) {
        Map<String, Boolean> declared = new LinkedHashMap<>();
        if (annotations == null) {
            return declared;
        }
        for (String hint : DEFAULTS.keySet()) {
            Boolean value = bool(annotations.get(hint));
            if (value != null) {
                declared.put(hint, value);
            }
        }
        return declared;
    }

    /** All four hints: the declared value, else the specification's default. */
    public static Map<String, Boolean> effective(Map<String, Object> annotations) {
        Map<String, Boolean> effective = new LinkedHashMap<>(DEFAULTS);
        effective.putAll(declared(annotations));
        return effective;
    }

    /** The hints whose value in force differs between two declarations, in a fixed order. */
    public static List<String> changed(Map<String, Object> before, Map<String, Object> after) {
        Map<String, Boolean> was = effective(before);
        Map<String, Boolean> now = effective(after);
        List<String> changed = new ArrayList<>();
        for (String hint : DEFAULTS.keySet()) {
            if (!was.get(hint).equals(now.get(hint))) {
                changed.add(hint);
            }
        }
        return changed;
    }

    /** The tool of that name in a server's catalog, or {@code null}. */
    public static McpToolDefinition find(McpServer server, String toolName) {
        if (server == null || server.getToolCatalog() == null || toolName == null) {
            return null;
        }
        for (McpToolDefinition tool : server.getToolCatalog()) {
            if (toolName.equals(tool.getName())) {
                return tool;
            }
        }
        return null;
    }

    /** Whether any tool in a catalog has annotations waiting for approval. */
    public static boolean anyPending(List<McpToolDefinition> catalog) {
        return catalog != null && catalog.stream().anyMatch(t -> t.getPendingAnnotations() != null);
    }

    /**
     * Approves every pending change in a catalog: the pending annotations become the ones in force. Called when an
     * operator releases the server's quarantine.
     *
     * @return the names of the tools whose annotations were approved
     */
    public static List<String> approvePending(List<McpToolDefinition> catalog) {
        List<String> approved = new ArrayList<>();
        if (catalog == null) {
            return approved;
        }
        for (McpToolDefinition tool : catalog) {
            if (tool.getPendingAnnotations() != null) {
                tool.setAnnotations(tool.getPendingAnnotations());
                tool.setPendingAnnotations(null);
                approved.add(tool.getName());
            }
        }
        return approved;
    }

    private static Boolean bool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s && ("true".equalsIgnoreCase(s.trim()) || "false".equalsIgnoreCase(s.trim()))) {
            return Boolean.valueOf(s.trim());
        }
        return null;
    }
}
