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
package com.dvarahq.mcp.core.provenance;

import com.dvarahq.gateway.core.mcp.McpToolAnnotationContradictions;
import com.dvarahq.gateway.core.mcp.McpToolAnnotations;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpToolOperatorClass;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A workspace's provenance rule on the MCP plane: once a session has taken in content from an untrusted
 * source, a consequential tool call in that session is flagged, held for approval or refused.
 *
 * <p>Four keys, operator keys in {@code Workspace.metadata}, read through {@code governanceSettings()}:</p>
 * <ul>
 *   <li>{@value #MODE_KEY}: {@code off} (also when unset), {@code flag}, {@code approve} or {@code deny}. Any other
 *       value reads as {@code flag}: it records and changes nothing, so a typo neither stops traffic nor hides the
 *       evidence.</li>
 *   <li>{@value #TRUSTED_KEY}: sources whose content is trusted. Each entry is {@code <server id>} (the whole server:
 *       its tools, resources and prompts) or {@code <server id>/<tool glob>}.</li>
 *   <li>{@value #CONSEQUENTIAL_KEY}: {@code <server id>/<tool glob>} entries that are consequential whatever the
 *       server claims, for a tool that says it is read-only and is not.</li>
 *   <li>{@value #EXEMPT_KEY}: {@code <server id>/<tool glob>} entries that are never gated.</li>
 * </ul>
 *
 * <p>Without entries the tool's own annotations decide, read as claims with the specification's cautious defaults
 * ({@link McpToolAnnotations}): a tool whose {@code openWorldHint} is true (the default) brings in untrusted content;
 * a tool whose {@code readOnlyHint} is false (the default) is consequential.</p>
 *
 * <p>A hint that {@link McpToolAnnotationContradictions} shows to be false is ignored, as
 * {@code McpDestructiveCalls} ignores one: {@code CLOSED_WORLD_BUT_FETCHES} makes the tool open-world, and
 * {@code READ_ONLY_BUT_WRITES} makes it consequential. Only the hints in force count, never ones waiting for approval.
 * The workspace lists still win over the hints and the contradictions.</p>
 *
 * <p>— between the two sits a person's setting on the tool ({@link McpToolOperatorClass}, from the synced
 * catalog). The order, strongest first: {@value #EXEMPT_KEY}, the {@value #CONSEQUENTIAL_KEY} and {@value #TRUSTED_KEY}
 * lists, the operator's setting ({@value #OPERATOR}), the hints with contradictions applied, the cautious defaults. A
 * setting left unset leaves that question to the hints.</p>
 *
 * <p>Lists are YAML lists or one string separated by commas or spaces. In a glob only {@code *} and {@code ?} are
 * special. Pure functions; the filter decides when to call them.</p>
 */
public final class McpProvenanceSettings {

    public static final String MODE_KEY = "mcp.provenance.mode";
    public static final String TRUSTED_KEY = "mcp.provenance.trusted";
    public static final String CONSEQUENTIAL_KEY = "mcp.provenance.consequential";
    public static final String EXEMPT_KEY = "mcp.provenance.exempt";

    /** A server id, then optionally one slash and a tool glob. */
    private static final Pattern ENTRY = Pattern.compile("[^/\\s,]{1,200}(/[^\\s,]{1,256})?");
    /** A server id, one slash and a tool glob. */
    private static final Pattern TOOL_ENTRY = Pattern.compile("[^/\\s,]{1,200}/[^\\s,]{1,256}");

    /** Consequential because a workspace list names the tool. */
    public static final String LISTED = "listed";
    /** Consequential because the tool does not claim to be read-only (the default when undeclared). */
    public static final String NOT_READ_ONLY = "not_read_only";
    /** Decided by a contradicted hint: the tool claims read-only, or closed-world, and plainly is not. */
    public static final String CONTRADICTED_HINT = "contradicted_hint";
    /**
     * — decided by a person's setting on the tool ({@code McpToolDefinition.operatorClass}): consequential, or
     * untrusted, because an operator said so.
     */
    public static final String OPERATOR = "operator";
    /** Untrusted because the tool claims to be open-world (the default when undeclared). */
    public static final String OPEN_WORLD = "open_world";

    public enum Mode { OFF, FLAG, APPROVE, DENY }

    private McpProvenanceSettings() {
    }

    /** The mode a stored value means. Unset or blank is off; a value that is none of the four reads as flag. */
    public static Mode mode(Object value) {
        if (value == null || value.toString().isBlank()) {
            return Mode.OFF;
        }
        return switch (value.toString().trim().toLowerCase(Locale.ROOT)) {
            case "off" -> Mode.OFF;
            case "flag" -> Mode.FLAG;
            case "approve" -> Mode.APPROVE;
            case "deny" -> Mode.DENY;
            default -> Mode.FLAG;
        };
    }

    /** Whether what this server or tool returns is trusted, by the workspace's list. */
    public static boolean trusted(Map<String, Object> settings, String serverId, String toolName) {
        return matches(entries(settings.get(TRUSTED_KEY)), serverId, toolName, true);
    }

    /**
     * Whether a tool brings untrusted content into the session: not trusted by the list, and open-world by its
     * annotations (the default when it declares none) or because its closed-world claim is contradicted.
     */
    public static boolean untrustedTool(Map<String, Object> settings, String serverId, McpToolDefinition tool,
                                        String toolName) {
        return untrustedReason(settings, serverId, tool, toolName) != null;
    }

    /**
     * Why a tool brings untrusted content into the session, or null when it does not: null when the workspace trusts
     * it, a person marked it trusted or it claims to be closed-world, {@value #OPERATOR} when a person marked it
     * not trusted, {@value #CONTRADICTED_HINT} when it claims closed-world but fetches the web,
     * and {@value #OPEN_WORLD} when its annotations say open-world (the default).
     */
    public static String untrustedReason(Map<String, Object> settings, String serverId, McpToolDefinition tool,
                                         String toolName) {
        if (trusted(settings, serverId, toolName)) {
            return null;
        }
        McpToolOperatorClass operator = tool != null ? tool.getOperatorClass() : null;
        if (operator != null && operator.trusted() != null) {
            // — a person's setting decides, after the workspace's list and before the hints.
            return operator.trusted() ? null : OPERATOR;
        }
        if (contradicted(tool, McpToolAnnotationContradictions.RULE_CLOSED_WORLD_FETCHES)) {
            return CONTRADICTED_HINT;
        }
        Map<String, Boolean> hints = McpToolAnnotations.effective(tool != null ? tool.getAnnotations() : null);
        return hints.get(McpToolAnnotations.OPEN_WORLD) ? OPEN_WORLD : null;
    }

    /**
     * Why a tool call is consequential, or null when it is not: {@value #LISTED} when the workspace names it,
     * {@value #OPERATOR} when a person marked the tool consequential,
     * {@value #CONTRADICTED_HINT} when it claims to be read-only but writes, {@value #NOT_READ_ONLY} when its
     * annotations do not claim it is read-only (the default), and null when it is exempt or truly claims to be
     * read-only.
     */
    public static String consequential(Map<String, Object> settings, String serverId, McpToolDefinition tool,
                                       String toolName) {
        if (matches(entries(settings.get(EXEMPT_KEY)), serverId, toolName, false)) {
            return null;
        }
        if (matches(entries(settings.get(CONSEQUENTIAL_KEY)), serverId, toolName, false)) {
            return LISTED;
        }
        McpToolOperatorClass operator = tool != null ? tool.getOperatorClass() : null;
        if (operator != null && operator.consequential() != null) {
            // — a person's setting decides, after the workspace's lists and before the hints.
            return operator.consequential() ? OPERATOR : null;
        }
        if (contradicted(tool, McpToolAnnotationContradictions.RULE_READ_ONLY_WRITES)) {
            return CONTRADICTED_HINT;
        }
        Map<String, Boolean> hints = McpToolAnnotations.effective(tool != null ? tool.getAnnotations() : null);
        return hints.get(McpToolAnnotations.READ_ONLY) ? null : NOT_READ_ONLY;
    }

    /** Whether {@code rule} fires on the tool's hints in force (not on ones waiting for approval). */
    private static boolean contradicted(McpToolDefinition tool, String rule) {
        if (tool == null) {
            return false;
        }
        for (McpToolAnnotationContradictions.Contradiction c : McpToolAnnotationContradictions.check(
                tool.getName(), tool.getDescription(), tool.getInputSchema(), tool.getAnnotations(), false)) {
            if (rule.equals(c.rule())) {
                return true;
            }
        }
        return false;
    }

    /** What is wrong with a workspace's keys; empty when they may be saved. */
    public static List<String> problems(Map<String, Object> settings) {
        List<String> problems = new ArrayList<>();
        if (settings == null) {
            return problems;
        }
        Object mode = settings.get(MODE_KEY);
        if (mode != null && !mode.toString().isBlank()) {
            String m = mode.toString().trim().toLowerCase(Locale.ROOT);
            if (!List.of("off", "flag", "approve", "deny").contains(m)) {
                problems.add(MODE_KEY + " must be 'off', 'flag', 'approve' or 'deny', not '" + abbreviate(m) + "'");
            }
        }
        listProblems(settings.get(TRUSTED_KEY), TRUSTED_KEY, ENTRY, "'<server id>' or '<server id>/<tool>'",
                problems);
        listProblems(settings.get(CONSEQUENTIAL_KEY), CONSEQUENTIAL_KEY, TOOL_ENTRY, "'<server id>/<tool>'",
                problems);
        listProblems(settings.get(EXEMPT_KEY), EXEMPT_KEY, TOOL_ENTRY, "'<server id>/<tool>'", problems);
        return problems;
    }

    private static void listProblems(Object value, String key, Pattern shape, String expected, List<String> problems) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?>) {
            problems.add(key + " must be a list of " + expected + " entries");
            return;
        }
        for (String entry : entries(value)) {
            if (!shape.matcher(entry).matches()) {
                problems.add(key + ": '" + abbreviate(entry) + "' is not " + expected);
            }
        }
    }

    /** The entries of a list value: a YAML list, or one string separated by commas or spaces. */
    static List<String> entries(Object value) {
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

    /**
     * Whether an entry names this server and tool. {@code <server>} alone names the whole server only when
     * {@code wholeServer} allows it; a call with no tool (a resource or a prompt) matches only a whole-server entry
     * or {@code <server>/*}.
     */
    private static boolean matches(List<String> entries, String serverId, String toolName, boolean wholeServer) {
        if (serverId == null) {
            return false;
        }
        for (String entry : entries) {
            int slash = entry.indexOf('/');
            if (slash < 0) {
                if (wholeServer && entry.equals(serverId)) {
                    return true;
                }
                continue;
            }
            if (!entry.substring(0, slash).equals(serverId)) {
                continue;
            }
            String glob = entry.substring(slash + 1);
            if (toolName == null ? glob.equals("*") : globMatches(glob, toolName)) {
                return true;
            }
        }
        return false;
    }

    /** Every character but {@code *} and {@code ?} is literal. */
    static boolean globMatches(String glob, String value) {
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

    private static String abbreviate(String s) {
        return s.length() > 64 ? s.substring(0, 64) + "…" : s;
    }
}
