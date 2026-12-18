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
package com.dvarahq.mcp.core.input;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The two workspace keys that decide what the gateway does with a tool server's sampling request, and the
 * rules every writer applies: the control plane workspace form, the workspace-admin page and the GitOps import.
 * <ul>
 *   <li>{@value #MODE_KEY}: {@code refuse} (also when unset) or {@code gateway}.</li>
 *   <li>{@value #MODEL_KEY}: the model the gateway asks the LLM plane for. Required
 *       with {@code gateway}; it still has to pass the workspace's routes, allow-list and policies.</li>
 *   <li>{@value #TOOLS_KEY}: {@code refuse} (also when unset) or {@code allow}. With {@code allow} the model may use
 *       the asking server's tools, and every tool call it asks for is checked as a {@code tools/call} of that tool
 *       would be. Only with {@code gateway}.</li>
 * </ul>
 * The gateway itself reads any other mode or tools value as {@code refuse}, so a typo never turns either on.
 *
 * <p>The control plane writes these keys and the gateway's
 * {@code McpInputRequestFilter} reads them, so the strings live here and the filter's constants point at them.
 */
public final class McpSamplingSettings {

    /** The workspace setting: {@code gateway} has the gateway answer sampling; anything else refuses it. */
    public static final String MODE_KEY = "mcp.input_requests.sampling";
    /** The workspace setting naming the model a sampling call asks the LLM plane for. */
    public static final String MODEL_KEY = "mcp.input_requests.sampling.model";
    /** The workspace setting: {@code allow} lets the model use the asking server's tools; anything else refuses it. */
    public static final String TOOLS_KEY = "mcp.input_requests.sampling.tools";
    public static final List<String> KEYS = List.of(MODE_KEY, MODEL_KEY, TOOLS_KEY);
    public static final String REFUSE = "refuse";
    /** The value of {@value #MODE_KEY} that turns it on. */
    public static final String GATEWAY = "gateway";
    /** The value of {@value #TOOLS_KEY} that turns tool use on. */
    public static final String ALLOW = "allow";

    /** A model name as the LLM plane takes it: letters, digits and {@code . _ : / @ -}, at most 200 characters. */
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9._:/@-]{1,200}");

    private McpSamplingSettings() {
    }

    /** The mode in its stored form ({@code refuse} or {@code gateway}), null when blank, or the trimmed input. */
    public static String canonicalMode(String mode) {
        String m = trimToNull(mode);
        return m == null ? null : m.toLowerCase(Locale.ROOT);
    }

    /** The tool-use setting trimmed and in lower case, as it is stored; null when blank. */
    public static String canonicalTools(String tools) {
        return canonicalMode(tools);
    }

    /** The model, trimmed; null when blank. */
    public static String canonicalModel(String model) {
        return trimToNull(model);
    }

    /** What is wrong with a pair of values; empty when they may be saved. */
    public static List<String> problems(String mode, String model) {
        return problems(mode, model, null);
    }

    /** What is wrong with the three values; empty when they may be saved. */
    public static List<String> problems(String mode, String model, String tools) {
        List<String> problems = new ArrayList<>();
        String m = canonicalMode(mode);
        String name = canonicalModel(model);
        if (m != null && !REFUSE.equals(m) && !GATEWAY.equals(m)) {
            problems.add(MODE_KEY + " must be 'refuse' or 'gateway', not '" + abbreviate(m) + "'");
        }
        if (name != null && !MODEL.matcher(name).matches()) {
            problems.add(MODEL_KEY + " is not a model name: '" + abbreviate(name) + "'");
        }
        if (GATEWAY.equals(m) && name == null) {
            problems.add(MODEL_KEY + " is required when " + MODE_KEY + " is 'gateway'");
        }
        String t = canonicalTools(tools);
        if (t != null && !REFUSE.equals(t) && !ALLOW.equals(t)) {
            problems.add(TOOLS_KEY + " must be 'refuse' or 'allow', not '" + abbreviate(t) + "'");
        }
        if (ALLOW.equals(t) && !GATEWAY.equals(m)) {
            problems.add(TOOLS_KEY + " can be 'allow' only when " + MODE_KEY + " is 'gateway'");
        }
        return problems;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private static String abbreviate(String value) {
        return value.length() > 64 ? value.substring(0, 64) + "…" : value;
    }
}
