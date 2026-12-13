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

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which of a workspace's approval rules cover a tool call: the tool globs and server ids that hold a call for a
 * person. One reading of the rules for every caller, the approval step that holds the call and the plane that refuses
 * it when no approval step is installed.
 *
 * <p>Each matched rule is named {@code tool:<glob>} or {@code server:<id>}.
 */
public final class McpApprovalRules {

    /** The workspace setting with the tool globs, comma separated. */
    public static final String TOOLS_KEY = "approval.required-tools";
    /** The workspace setting with the server ids, comma separated. */
    public static final String SERVERS_KEY = "approval.required-servers";

    private McpApprovalRules() {
    }

    /**
     * The rules among the typed lists that cover the call; empty when none does. A tool glob matches the whole tool
     * name; a server id must equal the call's.
     */
    public static Set<String> matched(String toolName, String serverId, List<String> tools, List<String> servers) {
        Set<String> matched = new LinkedHashSet<>();
        if (toolName != null && tools != null) {
            for (String pattern : tools) {
                if (globMatches(pattern, toolName)) {
                    matched.add("tool:" + pattern);
                }
            }
        }
        if (serverId != null && servers != null) {
            for (String id : servers) {
                if (id.equals(serverId)) {
                    matched.add("server:" + id);
                }
            }
        }
        return matched;
    }

    /**
     * The rules among the workspace's settings ({@value #TOOLS_KEY} and {@value #SERVERS_KEY}, comma separated) that
     * cover the call; empty when none does or the settings are null.
     */
    public static Set<String> matched(String toolName, String serverId, Map<String, Object> settings) {
        Set<String> matched = new LinkedHashSet<>();
        if (settings == null) {
            return matched;
        }
        String tools = text(settings.get(TOOLS_KEY));
        if (tools != null && toolName != null) {
            for (String pattern : tools.split(",")) {
                if (globMatches(pattern.trim(), toolName)) {
                    matched.add("tool:" + pattern.trim());
                }
            }
        }
        String servers = text(settings.get(SERVERS_KEY));
        if (servers != null && serverId != null) {
            for (String id : servers.split(",")) {
                if (id.trim().equals(serverId)) {
                    matched.add("server:" + id.trim());
                }
            }
        }
        return matched;
    }

    /** Whether the glob matches the whole value: {@code *} is any run of characters, {@code ?} one; all else literal. */
    public static boolean globMatches(String pattern, String value) {
        StringBuilder regex = new StringBuilder();
        for (char c : pattern.toCharArray()) {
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

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return text.isBlank() ? null : text;
    }
}
