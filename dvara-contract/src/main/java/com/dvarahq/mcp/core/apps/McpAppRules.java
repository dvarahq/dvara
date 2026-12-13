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
package com.dvarahq.mcp.core.apps;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Per-server and per-tool rules for MCP Apps: the workspace setting {@value #KEY}.
 *
 * <p>One rule per entry: {@code allow <server-id>}, {@code deny <server-id>}, {@code allow <server-id>/<tool>} or
 * {@code deny <server-id>/<tool>} (the {@code <server id>/<tool name>} form {@code mcp.response-projection.tools}
 * uses); {@code *} as the server means every server. The most specific rule decides: a rule for the tool, then one
 * for its server, then one for {@code *}. With no rule the workspace decides. So {@code deny github} with
 * {@code allow github/create_chart} keeps Apps for that one tool only, and a tool rule's {@code deny} beats its
 * server's {@code allow}.</p>
 *
 * <p><b>Narrow only.</b> A rule never grants Apps: it is consulted only where the caller, the workspace allow-list,
 * its policy and the server already agree to MCP Apps. Where a rule denies it, the tool is listed and called as text,
 * with no {@code _meta.ui}, and its template is not served.</p>
 */
public final class McpAppRules {

    /** The workspace setting. */
    public static final String KEY = "mcp.apps.rules";
    /** Every server. */
    public static final String ANY_SERVER = "*";

    /** No rule: the workspace decides for every tool. */
    public static final McpAppRules NONE = new McpAppRules(List.of(), false);
    /** Rules that could not be read: Apps is refused for every tool, the safe direction. */
    public static final McpAppRules UNREADABLE = new McpAppRules(List.of(), true);

    /** One rule. {@code tool} is {@code null} for a server rule. */
    public record Rule(boolean allow, String server, String tool) {
        @Override
        public String toString() {
            return (allow ? "allow " : "deny ") + target();
        }

        /** What the rule is about: {@code server} or {@code server/tool}. */
        public String target() {
            return server + (tool != null ? "/" + tool : "");
        }
    }

    private final List<Rule> rules;
    private final boolean unreadable;

    private McpAppRules(List<Rule> rules, boolean unreadable) {
        this.rules = List.copyOf(rules);
        this.unreadable = unreadable;
    }

    /** The rules of a setting value; a malformed entry is left out (it is refused on save and on import). */
    public static McpAppRules parse(Object value) {
        List<Rule> out = new ArrayList<>();
        for (String entry : entries(value)) {
            Rule rule = rule(entry);
            if (rule != null) {
                out.add(rule);
            }
        }
        return out.isEmpty() ? NONE : new McpAppRules(out, false);
    }

    public List<Rule> rules() {
        return rules;
    }

    /** Whether these rules could not be read, so they refuse everything. */
    public boolean unreadable() {
        return unreadable;
    }

    /** Whether Apps may be used for a tool of a server, the workspace allowing it. */
    public boolean allows(String serverId, String toolName) {
        Rule rule = deciding(serverId, toolName);
        return !unreadable && (rule == null || rule.allow());
    }

    /** The rule that decides for a tool, or {@code null} when none applies. */
    public Rule deciding(String serverId, String toolName) {
        Rule forTool = null;
        Rule forServer = null;
        Rule forAny = null;
        for (Rule r : rules) {
            if (r.tool() != null) {
                if (r.tool().equals(toolName) && (r.server().equals(serverId) || ANY_SERVER.equals(r.server()))) {
                    // A rule naming the server beats one for '*', whatever their order.
                    if (forTool == null || ANY_SERVER.equals(forTool.server())) {
                        forTool = r;
                    }
                }
            } else if (r.server().equals(serverId)) {
                forServer = forServer == null ? r : forServer;
            } else if (ANY_SERVER.equals(r.server())) {
                forAny = forAny == null ? r : forAny;
            }
        }
        return forTool != null ? forTool : forServer != null ? forServer : forAny;
    }

    /** The rules as stored: one per line, in the canonical form; {@code null} when there are none. */
    public static String normalise(Object value) {
        List<String> lines = new ArrayList<>();
        for (String entry : entries(value)) {
            Rule rule = rule(entry);
            lines.add(rule != null ? rule.toString() : entry.trim());
        }
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    /** What is wrong with a setting value, one message per bad entry; empty when it is fine. */
    public static List<String> problems(Object value) {
        List<String> problems = new ArrayList<>();
        Map<String, Rule> seen = new LinkedHashMap<>();
        for (String entry : entries(value)) {
            Rule rule = rule(entry);
            if (rule == null) {
                problems.add(KEY + ": '" + entry.trim() + "' is not a rule. Write 'allow <server-id>', "
                        + "'deny <server-id>', 'allow <server-id>/<tool>' or 'deny <server-id>/<tool>'; '*' as the "
                        + "server id means every server.");
                continue;
            }
            String target = rule.target();
            Rule earlier = seen.putIfAbsent(target, rule);
            if (earlier != null && earlier.allow() != rule.allow()) {
                problems.add(KEY + ": '" + target + "' is both allowed and denied.");
            }
        }
        return problems;
    }

    /** One rule, or {@code null} when the entry is not one. */
    static Rule rule(String entry) {
        String[] parts = entry.trim().split("\\s+");
        if (parts.length != 2) {
            return null;
        }
        String action = parts[0].toLowerCase(Locale.ROOT);
        if (!"allow".equals(action) && !"deny".equals(action)) {
            return null;
        }
        int slash = parts[1].indexOf('/');
        String server = slash < 0 ? parts[1] : parts[1].substring(0, slash);
        String tool = slash < 0 ? null : parts[1].substring(slash + 1);
        if (!ANY_SERVER.equals(server) && !server.matches(SERVER_ID)) {
            return null;
        }
        if (tool != null && !tool.matches(TOOL_NAME)) {
            return null;
        }
        return new Rule("allow".equals(action), server, tool);
    }

    /** A server id: letters, digits, {@code _ - .}. */
    private static final String SERVER_ID = "[A-Za-z0-9_.-]{1,128}";
    /** A tool name, as MCP allows it: letters, digits, {@code _ - . /}, 1 to 128 characters. */
    private static final String TOOL_NAME = "[A-Za-z0-9_./-]{1,128}";

    /** A YAML list, or one string with a rule per line or separated by commas. */
    static List<String> entries(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Collection<?> c) {
            for (Object o : c) {
                if (o != null) {
                    out.add(o.toString());
                }
            }
        } else if (value != null) {
            for (String s : value.toString().split("[,\\n\\r]+")) {
                out.add(s);
            }
        }
        out.removeIf(String::isBlank);
        return out;
    }
}
