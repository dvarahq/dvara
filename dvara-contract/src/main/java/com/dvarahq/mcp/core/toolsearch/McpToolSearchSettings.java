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
package com.dvarahq.mcp.core.toolsearch;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A workspace's tool search on the MCP plane: the synthetic {@value McpToolSearch#TOOL_NAME} tool, and
 * relevance filtering of {@code tools/list}.
 *
 * <p>Two operator keys in {@code Workspace.metadata}, read through {@code governanceSettings()} and carried in the
 * bundle's workspace entry:</p>
 * <ul>
 *   <li>{@value #MODE_KEY}: {@code off} (also when unset), {@code search} or {@code filter}. {@code search} adds the
 *       search tool to {@code tools/list} and changes nothing else. {@code filter} adds it too, and when the session's
 *       task is known, {@code tools/list} offers only the tools that best match it. Any other value reads as
 *       {@code off}: a typo never hides a tool. A GitOps import refuses it ({@link #problems}).</li>
 *   <li>{@value #TOP_K_KEY}: how many tools a filtered list or a search gives, 1 to {@value #MAX_TOP_K}.
 *       Unset, or a value that does not read, is {@value #DEFAULT_TOP_K}.</li>
 * </ul>
 *
 * <p>Neither key changes what a caller may call. Pure functions.</p>
 */
public final class McpToolSearchSettings {

    public static final String MODE_KEY = "mcp.tool-search.mode";
    public static final String TOP_K_KEY = "mcp.tool-search.top-k";

    public static final int DEFAULT_TOP_K = 10;
    public static final int MAX_TOP_K = 50;

    public enum Mode {
        OFF, SEARCH, FILTER;

        /** The value as it is written in the key and recorded. */
        public String value() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private McpToolSearchSettings() {
    }

    /** The mode a workspace's settings name. Unset, blank or unknown is off. */
    public static Mode mode(Map<String, Object> settings) {
        Object value = settings != null ? settings.get(MODE_KEY) : null;
        if (value == null) {
            return Mode.OFF;
        }
        return switch (value.toString().trim().toLowerCase(Locale.ROOT)) {
            case "search" -> Mode.SEARCH;
            case "filter" -> Mode.FILTER;
            default -> Mode.OFF;
        };
    }

    /** The number of tools a filtered list or a search gives: the key's value, else the default. */
    public static int topK(Map<String, Object> settings) {
        Integer parsed = parseTopK(settings != null ? settings.get(TOP_K_KEY) : null);
        return parsed != null ? parsed : DEFAULT_TOP_K;
    }

    private static Integer parseTopK(Object value) {
        if (value == null) {
            return null;
        }
        try {
            int k = value instanceof Number n ? n.intValue() : Integer.parseInt(value.toString().trim());
            return k >= 1 && k <= MAX_TOP_K ? k : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** What is wrong with a workspace's keys; empty when they may be saved. */
    public static List<String> problems(Map<String, Object> settings) {
        List<String> problems = new ArrayList<>();
        if (settings == null) {
            return problems;
        }
        Object mode = settings.get(MODE_KEY);
        if (mode != null) {
            String m = mode.toString().trim().toLowerCase(Locale.ROOT);
            if (!List.of("off", "search", "filter").contains(m)) {
                problems.add(MODE_KEY + " must be 'off', 'search' or 'filter', not '" + abbreviate(m) + "'");
            }
        }
        Object topK = settings.get(TOP_K_KEY);
        if (topK != null && (topK instanceof Boolean || parseTopK(topK) == null
                || topK instanceof Number n && n.doubleValue() != Math.rint(n.doubleValue()))) {
            problems.add(TOP_K_KEY + " must be a whole number from 1 to " + MAX_TOP_K + ", not '"
                    + abbreviate(topK.toString()) + "'");
        }
        return problems;
    }

    private static String abbreviate(String value) {
        return value.length() > 40 ? value.substring(0, 40) + "..." : value;
    }
}
