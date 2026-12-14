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
package com.dvarahq.gateway.core.a2a;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Which A2A extensions a workspace may use. An A2A extension is named by a URI
 * ({@code https://a2a-protocol.org/extensions/timestamp/v1}); its version is part of the URI. An entry is an exact
 * URI, or a URI prefix ending in {@code *} ({@code https://ext.example.com/*}), which allows every URI that starts
 * with the text before the {@code *}. Nothing listed means nothing allowed: an extension is denied unless an entry
 * allows it.
 *
 * <p>An entry that does not parse is left out and logged, so a typo denies rather than allows. {@code none} alone
 * allows nothing, for a workspace whose fleet default allows some. A GitOps import checks entries with
 * {@link #problems(Object)}.</p>
 */
public final class A2aExtensionAllowList {

    private static final Logger log = LoggerFactory.getLogger(A2aExtensionAllowList.class);

    /** The workspace setting the list is stored in. */
    public static final String KEY = "a2a.extensions.allowed";
    /** The value that allows no extension, for a workspace whose fleet default allows some. */
    public static final String NONE_VALUE = "none";
    /** The longest extension URI the gateway reads. */
    public static final int MAX_URI = 512;

    public static final A2aExtensionAllowList NONE = new A2aExtensionAllowList(List.of());

    /** One entry: an exact URI, or a prefix when it ended in {@code *}. */
    private record Entry(String uri, boolean prefix) {
    }

    private final List<Entry> entries;

    private A2aExtensionAllowList(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    /**
     * True for a URI the gateway accepts as an extension's name: absolute, {@code http} or {@code https}, a host, no
     * whitespace, comma or control character, at most {@value #MAX_URI} characters. A2A names extensions by URI and
     * sends them in a comma-separated header, so a comma can never be part of one.
     */
    public static boolean isExtensionUri(String uri) {
        if (uri == null || uri.isEmpty() || uri.length() > MAX_URI) {
            return false;
        }
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == ',') {
                return false;
            }
        }
        try {
            URI parsed = new URI(uri);
            String scheme = parsed.getScheme();
            return parsed.isAbsolute() && parsed.getHost() != null && scheme != null
                    && ("https".equals(scheme.toLowerCase(Locale.ROOT)) || "http".equals(scheme.toLowerCase(Locale.ROOT)));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Reads a list: a collection of entries, or one string of entries separated by commas or whitespace (how a
     * metadata value or a property arrives). Null or blank is the empty list.
     */
    public static A2aExtensionAllowList parse(Object value) {
        List<Entry> entries = new ArrayList<>();
        for (String s : entries(value)) {
            if (NONE_VALUE.equalsIgnoreCase(s)) {
                continue;   // "none" allows nothing: it adds no entry
            }
            Entry e = entry(s);
            if (e == null) {
                log.warn("Ignoring A2A extension allow-list entry '{}': not an http(s) extension URI or a URI "
                        + "prefix ending in *", echo(s));
            } else {
                entries.add(e);
            }
        }
        return new A2aExtensionAllowList(entries);
    }

    /** Null when the entry is malformed. */
    private static Entry entry(String s) {
        if (s.endsWith("*")) {
            String prefix = s.substring(0, s.length() - 1);
            // The prefix must itself name a host, so "https://*" cannot allow every extension by accident.
            return prefix.indexOf('*') < 0 && isExtensionUri(prefix) && hasPath(prefix) ? new Entry(prefix, true) : null;
        }
        return isExtensionUri(s) ? new Entry(s, false) : null;
    }

    /** True when the URI has at least the slash after its host, so a prefix is bounded to that host. */
    private static boolean hasPath(String uri) {
        try {
            String path = new URI(uri).getRawPath();
            return path != null && path.startsWith("/");
        } catch (Exception e) {
            return false;
        }
    }

    /** True when the list allows the extension. A URI that is not a valid extension URI is never allowed. */
    public boolean allows(String uri) {
        if (!isExtensionUri(uri)) {
            return false;
        }
        for (Entry e : entries) {
            if (e.prefix() ? uri.startsWith(e.uri()) : uri.equals(e.uri())) {
                return true;
            }
        }
        return false;
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /**
     * What is wrong with a value an import or a form would store, one message per malformed entry, each starting with
     * the key. Empty when it is fine. Blank is fine: it means the gateway default.
     */
    public static List<String> problems(Object value) {
        List<String> entries = entries(value);
        List<String> problems = new ArrayList<>();
        if (entries.stream().anyMatch(NONE_VALUE::equalsIgnoreCase) && entries.size() > 1) {
            problems.add(KEY + ": 'none' allows no extension and cannot be combined with other entries");
        }
        for (String e : entries) {
            if (!NONE_VALUE.equalsIgnoreCase(e) && entry(e) == null) {
                problems.add(KEY + ": '" + echo(e) + "' is not an http(s) extension URI or a URI prefix ending "
                        + "in * (such as https://ext.example.com/*)");
            }
        }
        return problems;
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

    /** Text from configuration or a caller, safe to log: printable ASCII only, at most 200 characters. */
    public static String echo(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length() && out.length() < 200; i++) {
            char c = raw.charAt(i);
            out.append(c >= 0x20 && c < 0x7f ? c : '?');
        }
        return out.toString();
    }
}
