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
package com.dvarahq.a2a.core.extension;

import com.dvarahq.gateway.core.a2a.A2aExtensionAllowList;
import com.dvarahq.gateway.core.a2a.A2aRequest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The A2A extension mechanism, read and written: the {@code A2A-Extensions} header, the extensions an Agent
 * Card declares, the {@code extensions} URI lists on a message and an artifact, and the fields a hop's audit events
 * carry. Pure functions; {@link A2aExtensionGovernor} decides. See {@code docs/adr/A2A-EXTENSIONS-GOVERNANCE.md}.
 */
public final class A2aExtensions {

    /** The header a client names the extensions it wants activated in, and an agent the ones it activated (§3.2.6). */
    public static final String HEADER = "A2A-Extensions";
    /** The most URIs read from one header; the rest are ignored, so a caller cannot make the gateway do unbounded work. */
    static final int MAX_REQUESTED = 32;

    private A2aExtensions() {
    }

    /** One extension a peer's Agent Card declares under {@code capabilities.extensions}. */
    public record Declared(String uri, boolean required) {
    }

    /**
     * The URIs of an {@code A2A-Extensions} header: comma-separated, possibly over several header lines, trimmed,
     * duplicates dropped, at most {@value #MAX_REQUESTED}. Null when there is no header; an entry that is not a valid
     * extension URI is kept, so the governor can refuse and record it.
     */
    public static List<String> parseHeader(Enumeration<String> values) {
        if (values == null || !values.hasMoreElements()) {
            return null;
        }
        List<String> lines = new ArrayList<>();
        while (values.hasMoreElements()) {
            lines.add(values.nextElement());
        }
        return parseHeader(lines);
    }

    /** The same, from header values already read. */
    public static List<String> parseHeader(Collection<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        Set<String> out = new LinkedHashSet<>();
        for (String line : values) {
            if (line == null) {
                continue;
            }
            for (String part : line.split(",")) {
                String uri = part.strip();
                if (!uri.isEmpty() && out.size() < MAX_REQUESTED) {
                    out.add(uri);
                }
            }
        }
        return List.copyOf(out);
    }

    /** The header value for a list of URIs, or null for none. */
    public static String headerValue(List<String> uris) {
        return uris == null || uris.isEmpty() ? null : String.join(", ", uris);
    }

    /**
     * The extensions a card declares under {@code capabilities.extensions}, in card order. An entry with no valid URI
     * is left out; {@code required} is true only for the JSON value {@code true} (or the text {@code "true"}).
     */
    public static List<Declared> declared(Map<String, Object> card) {
        List<Declared> out = new ArrayList<>();
        if (card == null || !(card.get("capabilities") instanceof Map<?, ?> caps)
                || !(caps.get("extensions") instanceof List<?> list)) {
            return out;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m && m.get("uri") instanceof String uri
                    && A2aExtensionAllowList.isExtensionUri(uri) && seen.add(uri)) {
                Object required = m.get("required");
                out.add(new Declared(uri, Boolean.TRUE.equals(required) || "true".equals(required)));
            }
        }
        return out;
    }

    /**
     * Removes, from an object in the internal (v0.3) form, every URI in an {@code extensions} list that is not in
     * {@code active}, and returns what it removed. It walks the places A2A puts a message or an artifact: the object
     * itself, {@code result}, {@code message}, {@code status.message}, {@code history[]}, {@code artifacts[]} and
     * {@code artifact}. An object that holds {@code parts} is a message or an artifact; its {@code extensions} list is
     * the one read. It never reads a part's content or {@code metadata}. A list that is not a list of strings is
     * removed whole, since nothing in it can be checked.
     */
    public static List<String> strip(Object node, Collection<String> active) {
        List<String> removed = new ArrayList<>();
        walk(node, active == null ? Set.of() : Set.copyOf(active), removed, 0);
        return removed;
    }

    @SuppressWarnings("unchecked")
    private static void walk(Object node, Set<String> active, List<String> removed, int depth) {
        if (!(node instanceof Map<?, ?> raw) || depth > 6) {
            return;
        }
        Map<String, Object> m = (Map<String, Object>) raw;
        if (m.containsKey("parts") && m.containsKey("extensions")) {
            Object listed = m.get("extensions");
            if (listed instanceof List<?> uris) {
                List<String> kept = new ArrayList<>();
                for (Object u : uris) {
                    if (u instanceof String s && active.contains(s)) {
                        kept.add(s);
                    } else {
                        removed.add(u instanceof String s ? s : String.valueOf(u));
                    }
                }
                if (kept.size() != uris.size()) {
                    if (kept.isEmpty()) {
                        m.remove("extensions");
                    } else {
                        m.put("extensions", kept);
                    }
                }
            } else if (listed != null) {
                removed.add(String.valueOf(listed));
                m.remove("extensions");
            }
        }
        for (String key : List.of("result", "message", "status", "artifact", "task", "statusUpdate", "artifactUpdate")) {
            walk(m.get(key), active, removed, depth + 1);
        }
        for (String key : List.of("history", "artifacts")) {
            if (m.get(key) instanceof List<?> items) {
                for (Object item : items) {
                    walk(item, active, removed, depth + 1);
                }
            }
        }
    }

    /**
     * The extension fields of a hop's audit events: {@code extensions_requested} (the caller's header),
     * {@code extensions_active} (what was sent to the peer) and {@code extensions_peer_activated} (what the peer said
     * it activated). Each is left out when it is null.
     */
    public static void stamp(Map<String, Object> payload, A2aRequest request) {
        if (request.getRequestedExtensions() != null) {
            payload.put("extensions_requested", clean(request.getRequestedExtensions()));
        }
        if (request.getActiveExtensions() != null) {
            payload.put("extensions_active", List.copyOf(request.getActiveExtensions()));
        }
        if (request.getPeerActivatedExtensions() != null) {
            payload.put("extensions_peer_activated", List.copyOf(request.getPeerActivatedExtensions()));
        }
    }

    /**
     * The peer's {@code A2A-Extensions} answer, kept to the extensions active on the hop: a peer cannot say it
     * activated one the gateway did not send. Null when the peer sent no such header.
     */
    public static List<String> peerActivated(Collection<String> headerValues, List<String> active) {
        List<String> said = parseHeader(headerValues);
        if (said == null) {
            return null;
        }
        Set<String> sent = active == null ? Set.of() : Set.copyOf(active);
        return said.stream().filter(sent::contains).toList();
    }

    /** Caller text for the record: each URI made printable, at most 200 characters. */
    static List<String> clean(List<String> uris) {
        return uris.stream().map(A2aExtensionAllowList::echo).toList();
    }
}
