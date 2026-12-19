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
package com.dvarahq.core.workspace;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The workspace setting that lets a {@code /v1/responses} call use tools the provider runs itself, and the rules
 * every writer applies: a workspace page, the GitOps import, a {@code gateway.yaml} workspace's {@code metadata}.
 *
 * <p>{@value #KEY} lists the provider-run tool types the workspace allows: any of {@code web_search} (every
 * {@code web_search*} variant), {@code file_search}, {@code code_interpreter}, {@code image_generation} and
 * {@code mcp}. It is a list, or one string with the types separated by commas or spaces. Unset or empty allows
 * none, which is how every workspace starts.</p>
 *
 * <p>An allowed type is sent on only on a direct route to OpenAI's or Azure OpenAI's Responses API. A computer-use
 * tool is never allowed: it acts on a machine the gateway cannot see. The gateway reads any other value as not
 * allowed, so a typo never turns a tool on.</p>
 */
public final class ResponsesHostedToolsSettings {

    /** The workspace setting listing the provider-run tool types a {@code /v1/responses} call may use. */
    public static final String KEY = "responses.hosted_tools";

    /** Web search, in every variant the provider names ({@code web_search}, {@code web_search_preview}, ...). */
    public static final String WEB_SEARCH = "web_search";
    public static final String FILE_SEARCH = "file_search";
    public static final String CODE_INTERPRETER = "code_interpreter";
    public static final String IMAGE_GENERATION = "image_generation";
    /** A remote MCP server, allowed only when it is this gateway's own MCP endpoint. */
    public static final String MCP = "mcp";

    /** The values {@value #KEY} may hold, in the order they are written. */
    public static final List<String> TYPES = List.of(WEB_SEARCH, FILE_SEARCH, CODE_INTERPRETER, IMAGE_GENERATION, MCP);

    private ResponsesHostedToolsSettings() {
    }

    /**
     * The setting a tool type falls under: {@code web_search} for every {@code web_search*} type, the type itself
     * for the other four, null for a type no value of {@value #KEY} can allow (a computer-use tool, or any other).
     */
    public static String settingFor(String toolType) {
        if (toolType == null) {
            return null;
        }
        if (toolType.startsWith(WEB_SEARCH)) {
            return WEB_SEARCH;
        }
        return TYPES.contains(toolType) ? toolType : null;
    }

    /** Whether the tool type is a computer-use tool, which no setting allows. */
    public static boolean neverAllowed(String toolType) {
        return toolType != null && toolType.startsWith("computer_use");
    }

    /**
     * The types a stored value allows, each trimmed and in lower case, a {@code web_search*} variant read as
     * {@code web_search}; an entry that names no known type is left out. Empty for null, blank or an unreadable value.
     */
    public static Set<String> allowed(Object value) {
        Set<String> out = new LinkedHashSet<>();
        for (String entry : entries(value)) {
            String setting = settingFor(entry);
            if (setting != null) {
                out.add(setting);
            }
        }
        return Set.copyOf(out);
    }

    /** The entries of a stored value that name no type it can allow; empty when every entry is known. */
    public static List<String> unknown(Object value) {
        List<String> out = new ArrayList<>();
        for (String entry : entries(value)) {
            if (settingFor(entry) == null) {
                out.add(entry);
            }
        }
        return out;
    }

    /** The value in its stored form: the known types, in the order of {@link #TYPES}; null when it allows none. */
    public static List<String> canonical(Object value) {
        Set<String> allowed = allowed(value);
        List<String> out = TYPES.stream().filter(allowed::contains).toList();
        return out.isEmpty() ? null : out;
    }

    /** What is wrong with a value; empty when it may be saved. */
    public static List<String> problems(Object value) {
        List<String> problems = new ArrayList<>();
        if (value != null && !(value instanceof String) && !(value instanceof Collection<?>)) {
            problems.add(KEY + " must be a list of tool types or one string of them");
            return problems;
        }
        for (String entry : unknown(value)) {
            if (neverAllowed(entry)) {
                problems.add(KEY + " cannot allow '" + abbreviate(entry) + "': a computer-use tool is never "
                        + "allowed on /v1/responses");
            } else {
                problems.add(KEY + " names '" + abbreviate(entry) + "', which is not one of "
                        + String.join(", ", TYPES));
            }
        }
        return problems;
    }

    private static List<String> entries(Object value) {
        List<String> raw = new ArrayList<>();
        if (value instanceof String s) {
            for (String part : s.split("[,\\s]+")) {
                raw.add(part);
            }
        } else if (value instanceof Collection<?> items) {
            for (Object item : items) {
                if (item != null) {
                    raw.add(item.toString());
                }
            }
        }
        List<String> out = new ArrayList<>();
        for (String r : raw) {
            String t = r.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    private static String abbreviate(String value) {
        return value.length() > 64 ? value.substring(0, 64) + "…" : value;
    }
}
