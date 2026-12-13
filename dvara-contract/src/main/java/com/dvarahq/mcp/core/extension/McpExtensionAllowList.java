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
package com.dvarahq.mcp.core.extension;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Which MCP extensions a workspace may use. An entry is an exact identifier
 * ({@code io.modelcontextprotocol/tasks}), every extension of a vendor ({@code com.example/*}), or an identifier
 * pinned to a version ({@code com.example/charts@2}, compared with the {@code version} in the extension's settings).
 * Nothing listed means nothing allowed: an extension is denied unless an entry allows it.
 *
 * <p>An entry that does not parse is left out and logged, so a typo denies rather than allows. {@code none} alone
 * allows nothing, for a workspace whose fleet default allows some. The control plane checks entries on save with
 * {@link #problems(Object)}.</p>
 */
public final class McpExtensionAllowList {

    /**
     * The workspace setting that replaces the fleet default (1.5: the control plane writes it, the gateway's
     * {@code McpExtensionGovernor} reads it, so the key lives here with the rules that check it).
     */
    public static final String WORKSPACE_KEY = "mcp.extensions.allowed";

    private static final Logger log = LoggerFactory.getLogger(McpExtensionAllowList.class);

    /** The workspace setting this list is stored in. */
    static final String KEY = WORKSPACE_KEY;

    /**
     * The identifier rule MCP gives {@code _meta} keys, with the prefix required: dot-separated labels that start
     * with a letter and end with a letter or digit, a slash, then a name that starts and ends with a letter or
     * digit and may hold hyphens, underscores and dots.
     */
    private static final Pattern IDENTIFIER = Pattern.compile(
            "[a-zA-Z](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?(?:\\.[a-zA-Z](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?)*"
                    + "/[a-zA-Z0-9](?:[a-zA-Z0-9._-]*[a-zA-Z0-9])?");
    private static final Pattern PREFIX = Pattern.compile(
            "[a-zA-Z](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?(?:\\.[a-zA-Z](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?)*");

    /** Why an extension was not granted. */
    public enum Reason {
        NOT_ALLOWED("not_allowed"),
        VERSION_NOT_ALLOWED("version_not_allowed"),
        INVALID_IDENTIFIER("invalid_identifier");

        private final String value;

        Reason(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    private record Entry(String id, String vendorPrefix, String version) {
    }

    public static final McpExtensionAllowList NONE = new McpExtensionAllowList(List.of());

    private final List<Entry> entries;

    private McpExtensionAllowList(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    /** True for a well-formed extension identifier. */
    public static boolean isIdentifier(String id) {
        return id != null && IDENTIFIER.matcher(id).matches();
    }

    /**
     * Reads a list: a collection of entries, or one string of entries separated by commas or whitespace (how a
     * metadata value or a property arrives). Null or blank is the empty list.
     */
    public static McpExtensionAllowList parse(Object value) {
        List<Entry> entries = new ArrayList<>();
        for (String s : entries(value)) {
            if (NONE_VALUE.equalsIgnoreCase(s)) {
                continue;   // "none" allows nothing: it adds no entry
            }
            Entry e = entry(s);
            if (e == null) {
                log.warn("Ignoring MCP extension allow-list entry '{}': not vendor-prefix/name, vendor-prefix/* "
                        + "or vendor-prefix/name@version", s);
            } else {
                entries.add(e);
            }
        }
        return new McpExtensionAllowList(entries);
    }

    /** Null when the entry is malformed. */
    static Entry entry(String s) {
        if (s.endsWith("/*")) {
            String prefix = s.substring(0, s.length() - 2);
            return PREFIX.matcher(prefix).matches() ? new Entry(null, prefix, null) : null;
        }
        int at = s.indexOf('@');
        String id = at < 0 ? s : s.substring(0, at);
        String version = at < 0 ? null : s.substring(at + 1);
        if (!isIdentifier(id) || (version != null && version.isBlank())) {
            return null;
        }
        return new Entry(id, null, version);
    }

    /** Null when the list allows the extension; otherwise why not. */
    public Reason check(String id, Map<String, Object> settings) {
        if (!isIdentifier(id)) {
            return Reason.INVALID_IDENTIFIER;
        }
        String version = versionOf(settings);
        boolean idMatched = false;
        for (Entry e : entries) {
            boolean matches = e.id() != null ? e.id().equals(id) : id.startsWith(e.vendorPrefix() + "/");
            if (!matches) {
                continue;
            }
            idMatched = true;
            if (e.version() == null || e.version().equals(version)) {
                return null;
            }
        }
        return idMatched ? Reason.VERSION_NOT_ALLOWED : Reason.NOT_ALLOWED;
    }

    /** The {@code version} an extension's settings declare, as text, or null. */
    public static String versionOf(Map<String, Object> settings) {
        Object v = settings != null ? settings.get("version") : null;
        return v != null ? v.toString() : null;
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }
    /** The value that allows no extension, for a workspace whose fleet default allows some. */
    public static final String NONE_VALUE = "none";

    /**
     * What is wrong with a value a form or an import would store, one message per malformed entry, each
     * starting with the key. Empty when it is fine. Blank is fine: it means the gateway default.
     */
    public static List<String> problems(Object value) {
        List<String> entries = entries(value);
        List<String> problems = new ArrayList<>();
        if (entries.stream().anyMatch(NONE_VALUE::equalsIgnoreCase) && entries.size() > 1) {
            problems.add(KEY + ": 'none' allows no extension and cannot be combined with other entries");
        }
        for (String e : entries) {
            if (!NONE_VALUE.equalsIgnoreCase(e) && entry(e) == null) {
                problems.add(KEY + ": '" + e + "' is not vendor-prefix/name, vendor-prefix/* or "
                        + "vendor-prefix/name@version");
            }
        }
        return problems;
    }

    /**
     * The stored form of what a user typed: the entries joined by a comma and a space, {@code none} in lower
     * case, or null for blank (the gateway default).
     */
    public static String normalise(String value) {
        List<String> entries = entries(value);
        if (entries.isEmpty()) {
            return null;
        }
        return String.join(", ", entries.stream()
                .map(e -> NONE_VALUE.equalsIgnoreCase(e) ? NONE_VALUE : e).toList());
    }

    /** The entries of a list, or of one string separated by commas or whitespace; blanks dropped. */
    private static List<String> entries(Object value) {
        List<String> raw = new ArrayList<>();
        if (value instanceof Collection<?> c) {
            c.forEach(v -> {
                if (v != null) {
                    raw.addAll(List.of(v.toString().split("[,\\s]+")));
                }
            });
        } else if (value != null) {
            raw.addAll(List.of(value.toString().split("[,\\s]+")));
        }
        return raw.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
