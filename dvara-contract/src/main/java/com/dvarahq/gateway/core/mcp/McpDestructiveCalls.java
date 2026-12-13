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
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * the workspace switch "Every destructive operation waits for a person", and which tool calls it holds.
 *
 * <p>Two keys in the workspace's {@code approval} settings area:</p>
 * <ul>
 *   <li>{@value #SWITCH_KEY}: {@code true} or {@code false}. <b>Unset means off</b>, so a workspace that existed
 *       before 1.18.0, or one a gateway reads from a file, holds nothing new on an upgrade. The control plane writes it
 *       {@code true} when it creates a workspace (the create page and a signup), so a new workspace starts with
 *       it on. A GitOps import keeps what its file says.</li>
 *   <li>{@value #EXEMPT_KEY}: {@code <server id>/<tool glob>} entries the switch never holds, in the shape of the
 *       provenance exempt list ({@code mcp.provenance.exempt}). A YAML list, or one string separated by commas or
 *       spaces. In a glob only {@code *} and {@code ?} are special.</li>
 * </ul>
 *
 * <p><b>What counts as destructive</b> (owner decision, 28 November 2026): the tool's {@code readOnlyHint} in force is
 * false and its {@code destructiveHint} in force is true. The hints come from the synced catalog, never from the
 * caller, and only the approved ones count (a changed hint waits in {@code pendingAnnotations} until it is released).
 * An undeclared hint takes MCP's cautious default, so a tool that declares no hints is destructive. A hint that
 * {@link McpToolAnnotationContradictions} shows to be false is ignored: {@code NOT_DESTRUCTIVE_BUT_DELETES} makes the
 * tool destructive, and {@code READ_ONLY_BUT_WRITES} drops its read-only claim. A tool that is not in the server's
 * synced catalog is held too: with nothing to read, the switch fails closed.
 *
 * <p>The switch only adds holds: it never removes one that a listed tool or server, or any other rule, asks for.
 * Pure functions.</p>
 */
public final class McpDestructiveCalls {

    public static final String SWITCH_KEY = "approval.destructive";
    public static final String EXEMPT_KEY = "approval.destructive-exempt";

    /** Why a call is destructive: by its hints in force (or their defaults), or because a hint is contradicted. */
    public static final String BY_HINTS = "hints";
    /** The tool claims it is not destructive, but it deletes ({@code NOT_DESTRUCTIVE_BUT_DELETES}). */
    public static final String BY_CONTRADICTION = "contradicted_hint";
    /** The tool is not in the server's synced catalog. */
    public static final String NOT_IN_CATALOG = "not_in_catalog";

    /** A server id, one slash and a tool glob, as the provenance exempt list. */
    private static final Pattern TOOL_ENTRY = Pattern.compile("[^/\\s,]{1,200}/[^\\s,]{1,256}");

    private McpDestructiveCalls() {
    }

    /** Whether the switch is on: {@code true} only. Unset, and any other value, is off. */
    public static boolean on(Map<String, Object> settings) {
        Object value = settings == null ? null : settings.get(SWITCH_KEY);
        return value != null && "true".equalsIgnoreCase(value.toString().trim());
    }

    /**
     * Why a call to {@code toolName} on {@code server} is destructive, or null when it is not. Reads the server's
     * synced catalog only.
     */
    public static String destructive(McpServer server, String toolName) {
        McpToolDefinition tool = McpToolAnnotations.find(server, toolName);
        return tool == null ? NOT_IN_CATALOG : destructive(tool);
    }

    /** Why a call to this catalog tool is destructive, or null when it is not. */
    public static String destructive(McpToolDefinition tool) {
        if (tool == null) {
            return NOT_IN_CATALOG;
        }
        Map<String, Boolean> hints = McpToolAnnotations.effective(tool.getAnnotations());
        boolean readOnly = hints.get(McpToolAnnotations.READ_ONLY);
        boolean destructive = hints.get(McpToolAnnotations.DESTRUCTIVE);
        boolean contradicted = false;
        for (McpToolAnnotationContradictions.Contradiction c : McpToolAnnotationContradictions.check(
                tool.getName(), tool.getDescription(), tool.getInputSchema(), tool.getAnnotations(), false)) {
            if (McpToolAnnotationContradictions.RULE_READ_ONLY_WRITES.equals(c.rule())) {
                readOnly = false;
            } else if (McpToolAnnotationContradictions.RULE_NOT_DESTRUCTIVE_DELETES.equals(c.rule())) {
                destructive = true;
                contradicted = true;
            }
        }
        if (readOnly || !destructive) {
            return null;
        }
        return contradicted ? BY_CONTRADICTION : BY_HINTS;
    }

    /** Whether the workspace exempts {@code toolName} on {@code serverId} from the switch. */
    public static boolean exempt(Map<String, Object> settings, String serverId, String toolName) {
        if (settings == null || serverId == null || toolName == null) {
            return false;
        }
        for (String entry : entries(settings.get(EXEMPT_KEY))) {
            int slash = entry.indexOf('/');
            if (slash > 0 && entry.substring(0, slash).equals(serverId)
                    && globMatches(entry.substring(slash + 1), toolName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The rule the switch adds for this call, or null when it holds nothing: the switch is off, the tool is exempt,
     * or the call is not destructive. The rule names why: {@code destructive:<server>/<tool>} with the reason.
     */
    public static String hold(Map<String, Object> settings, McpServer server, String serverId, String toolName) {
        if (!on(settings) || toolName == null || exempt(settings, serverId, toolName)) {
            return null;
        }
        String why = destructive(server, toolName);
        return why == null ? null : "destructive:" + serverId + "/" + toolName + " (" + why + ")";
    }

    /** What is wrong with the two keys; empty when they may be saved. */
    public static List<String> problems(Map<String, Object> settings) {
        List<String> problems = new ArrayList<>();
        if (settings == null) {
            return problems;
        }
        Object value = settings.get(SWITCH_KEY);
        if (value != null && !value.toString().isBlank()
                && !List.of("true", "false").contains(value.toString().trim().toLowerCase(java.util.Locale.ROOT))) {
            problems.add(SWITCH_KEY + " must be true or false");
        }
        Object exempt = settings.get(EXEMPT_KEY);
        if (exempt instanceof Map<?, ?>) {
            problems.add(EXEMPT_KEY + " must be a list of '<server id>/<tool>' entries");
        } else {
            for (String entry : entries(exempt)) {
                if (!TOOL_ENTRY.matcher(entry).matches()) {
                    problems.add(EXEMPT_KEY + ": '" + (entry.length() > 64 ? entry.substring(0, 64) + "…" : entry)
                            + "' is not '<server id>/<tool>'");
                }
            }
        }
        return problems;
    }

    /** The entries of a list value: a YAML list, or one string separated by commas or spaces. */
    public static List<String> entries(Object value) {
        List<String> out = new ArrayList<>();
        if (value == null) {
            return out;
        }
        if (value instanceof Collection<?> c) {
            for (Object o : c) {
                if (o != null) {
                    out.addAll(entries(o));
                }
            }
            return out;
        }
        for (String part : value.toString().split("[,\\s]+")) {
            if (!part.isBlank()) {
                out.add(part.trim());
            }
        }
        return out;
    }

    private static boolean globMatches(String glob, String value) {
        StringBuilder regex = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.matches(regex.toString(), value);
    }
}
