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
package com.dvarahq.a2a.core.wire;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Message parts at both A2A versions, and the one form the gateway governs.
 *
 * <p><b>v0.3</b> (§6.5): a part names its kind, {@code {"kind":"text","text":…}}, {@code {"kind":"file","file":
 * {"bytes"|"uri":…,"mimeType","name"}}} or {@code {"kind":"data","data":{…}}}. <b>v1.0</b> (§4.1.6, {@code a2a.proto}
 * {@code message Part}): one {@code Part} whose content is a {@code oneof} of {@code text}, {@code raw} (base64
 * bytes), {@code url} or {@code data} (any JSON value), with {@code mediaType} and {@code filename} on every part.
 * There is no {@code kind}: the member that is present says what the part is.</p>
 *
 * <p><b>The internal form is the v0.3 part</b>, the shape the PII scan, the stream guard and the push receiver have
 * always read. Three things a v1.0 part can carry have no v0.3 field, and are kept on the internal part so a 1.0 to
 * 1.0 hop loses nothing: {@code mediaType} and {@code filename} on a text or data part, and {@code data} that is not
 * an object. Writing such a part at v0.3 refuses it ({@link A2aWireException.Kind#UNTRANSLATABLE}), except a
 * {@code mediaType} that is the v0.3 meaning anyway ({@code text/plain} on text, {@code application/json} on data).</p>
 *
 * <p>Every reader here is exhaustive: a part that is not exactly one known kind, or that carries a member the version
 * does not define, is {@link A2aWireException.Kind#INVALID}. Nothing is skipped.</p>
 */
public final class A2aWireParts {

    public static final String KIND_TEXT = "text";
    public static final String KIND_FILE = "file";
    public static final String KIND_DATA = "data";

    private static final Set<String> V1_MEMBERS = Set.of("text", "raw", "url", "data", "metadata", "filename",
            "mediaType");
    private static final Set<String> V1_CONTENT = Set.of("text", "raw", "url", "data");
    private static final Set<String> V03_MEMBERS = Set.of("kind", "text", "file", "data", "metadata");
    private static final Set<String> V03_FILE_MEMBERS = Set.of("bytes", "uri", "mimeType", "name");
    /** The members a v1.0 text or data part may add to the internal v0.3 part. */
    private static final Set<String> INTERNAL_EXTRAS = Set.of("mediaType", "filename");

    private A2aWireParts() {
    }

    // ------------------------------------------------------------------ v1.0 -> internal

    /** Reads a v1.0 part into the internal form. */
    static Map<String, Object> fromV1(Object raw, String path) {
        Map<String, Object> part = object(raw, path, "a part must be an object");
        unknownMembers(part, V1_MEMBERS, path);
        List<String> content = new ArrayList<>();
        for (String member : V1_CONTENT) {
            if (part.get(member) != null) {
                content.add(member);
            }
        }
        if (content.size() != 1) {
            throw A2aWireException.invalid(path, content.isEmpty()
                    ? "a part must have one of text, raw, url or data"
                    : "a part must have exactly one of text, raw, url or data, not " + String.join(" and ", content));
        }
        // MediaType and filename have no presence in a2a.proto, so a ProtoJSON writer may send them as "" (the
        // official SDK's JSON-RPC transport always does). "" is unset; read as a value, it made every part from such a
        // peer untranslatable for an A2A 0.3 caller ("no filename on a text part").
        String mediaType = unsetIfEmpty(optionalString(part, "mediaType", path));
        String filename = unsetIfEmpty(optionalString(part, "filename", path));
        Map<String, Object> out = new LinkedHashMap<>();
        switch (content.get(0)) {
            case "text" -> {
                out.put("kind", KIND_TEXT);
                out.put("text", string(part.get("text"), path + ".text"));
                putIfNotNull(out, "mediaType", mediaType);
                putIfNotNull(out, "filename", filename);
            }
            case "raw", "url" -> {
                Map<String, Object> file = new LinkedHashMap<>();
                if (part.get("raw") != null) {
                    file.put("bytes", base64(part.get("raw"), path + ".raw"));
                } else {
                    file.put("uri", string(part.get("url"), path + ".url"));
                }
                putIfNotNull(file, "mimeType", mediaType);
                putIfNotNull(file, "name", filename);
                out.put("kind", KIND_FILE);
                out.put("file", file);
            }
            default -> {
                out.put("kind", KIND_DATA);
                out.put("data", part.get("data"));
                putIfNotNull(out, "mediaType", mediaType);
                putIfNotNull(out, "filename", filename);
            }
        }
        putMetadata(out, part, path);
        return out;
    }

    // ------------------------------------------------------------------ internal -> v1.0

    /**
     * Writes an internal part (a v0.3 part, or one read from v1.0) at v1.0. A v0.3 part with no {@code kind} is read
     * by the member it has, as v0.3 senders often omit it.
     */
    static Map<String, Object> toV1(Object raw, String path) {
        Map<String, Object> part = object(raw, path, "a part must be an object");
        String kind = kind03(part, path, true);
        Map<String, Object> out = new LinkedHashMap<>();
        switch (kind) {
            case KIND_TEXT -> {
                unknownMembers(part, union(V03_MEMBERS, INTERNAL_EXTRAS), path);
                noOtherContent(part, "text", path);
                out.put("text", string(part.get("text"), path + ".text"));
                putIfNotNull(out, "mediaType", optionalString(part, "mediaType", path));
                putIfNotNull(out, "filename", optionalString(part, "filename", path));
            }
            case KIND_FILE -> {
                unknownMembers(part, V03_MEMBERS, path);
                noOtherContent(part, "file", path);
                Map<String, Object> file = file03(part.get("file"), path + ".file");
                if (file.get("bytes") != null) {
                    out.put("raw", file.get("bytes"));
                } else {
                    out.put("url", file.get("uri"));
                }
                putIfNotNull(out, "mediaType", (String) file.get("mimeType"));
                putIfNotNull(out, "filename", (String) file.get("name"));
            }
            default -> {
                unknownMembers(part, union(V03_MEMBERS, INTERNAL_EXTRAS), path);
                noOtherContent(part, "data", path);
                if (part.get("data") == null) {
                    throw A2aWireException.invalid(path, "a data part must have data");
                }
                out.put("data", part.get("data"));
                putIfNotNull(out, "mediaType", optionalString(part, "mediaType", path));
                putIfNotNull(out, "filename", optionalString(part, "filename", path));
            }
        }
        putMetadata(out, part, path);
        return out;
    }

    // ------------------------------------------------------------------ v0.3 checks and fitting

    /**
     * Checks one v0.3 part and returns its kind. The kind may be missing when the member that is present says it;
     * a part that is not one known kind, or that has a member v0.3 does not define, is refused.
     */
    static String check03(Object raw, String path) {
        Map<String, Object> part = object(raw, path, "a part must be an object");
        unknownMembers(part, V03_MEMBERS, path);
        String kind = kind03(part, path, false);
        switch (kind) {
            case KIND_TEXT -> {
                noOtherContent(part, "text", path);
                string(part.get("text"), path + ".text");
            }
            case KIND_FILE -> {
                noOtherContent(part, "file", path);
                file03(part.get("file"), path + ".file");
            }
            default -> {
                noOtherContent(part, "data", path);
                if (part.get("data") == null) {
                    throw A2aWireException.invalid(path, "a data part must have data");
                }
            }
        }
        if (part.get("metadata") != null && !(part.get("metadata") instanceof Map<?, ?>)) {
            throw A2aWireException.invalid(path + ".metadata", "metadata must be an object");
        }
        return kind;
    }

    /**
     * Makes an internal part fit v0.3, in place: the members only v1.0 has are removed where they say nothing v0.3
     * does not already say, and refused where they do.
     */
    static void fitTo03(Map<String, Object> part, String path) {
        String kind = kind03(part, path, true);
        Object mediaType = part.remove("mediaType");
        Object filename = part.remove("filename");
        if (filename != null) {
            throw A2aWireException.untranslatable(path, "A2A 0.3 has no filename on a " + kind + " part");
        }
        if (KIND_TEXT.equals(kind) && mediaType != null && !"text/plain".equals(mediaType)) {
            throw A2aWireException.untranslatable(path, "A2A 0.3 has no media type on a text part, and this one is "
                    + "not text/plain");
        }
        if (KIND_DATA.equals(kind)) {
            if (mediaType != null && !"application/json".equals(mediaType)) {
                throw A2aWireException.untranslatable(path, "A2A 0.3 has no media type on a data part, and this "
                        + "one is not application/json");
            }
            if (!(part.get("data") instanceof Map<?, ?>)) {
                throw A2aWireException.untranslatable(path + ".data", "A2A 0.3 data must be a JSON object");
            }
        }
        check03(part, path);
    }

    // ------------------------------------------------------------------ walking a tree for its parts

    /** What to do with one part found in a tree. */
    @FunctionalInterface
    public interface PartVisitor {
        void visit(Map<String, Object> part, String path);
    }

    /**
     * Visits every part in a tree: each element of every {@code parts} array, wherever it is (a message, a task's
     * history, an artifact, a status message, a stream event). A part's own content and any {@code metadata} are not
     * walked into, so a caller's data that happens to hold a {@code parts} key is not read as parts. An element of a
     * {@code parts} array that is not an object is refused, never skipped.
     */
    @SuppressWarnings("unchecked")
    public static void walk(Object node, String path, PartVisitor visitor) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) map).entrySet()) {
                String key = e.getKey();
                if ("metadata".equals(key)) {
                    continue;
                }
                String at = path.isEmpty() ? key : path + "." + key;
                if ("parts".equals(key) && e.getValue() instanceof List<?> parts) {
                    for (int i = 0; i < parts.size(); i++) {
                        Object p = parts.get(i);
                        if (!(p instanceof Map<?, ?>)) {
                            throw A2aWireException.invalid(at + "[" + i + "]", "a part must be an object");
                        }
                        visitor.visit((Map<String, Object>) p, at + "[" + i + "]");
                    }
                } else if ("parts".equals(key) && e.getValue() != null) {
                    throw A2aWireException.invalid(at, "parts must be an array");
                } else {
                    walk(e.getValue(), at, visitor);
                }
            }
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                walk(list.get(i), path + "[" + i + "]", visitor);
            }
        }
    }

    /** Checks every part in a v0.3 tree. */
    public static void check03Tree(Object node, String path) {
        walk(node, path, A2aWireParts::check03);
    }

    /** Makes every part in an internal tree fit v0.3. */
    static void fit03Tree(Object node, String path) {
        walk(node, path, A2aWireParts::fitTo03);
    }

    // ------------------------------------------------------------------ helpers

    private static String kind03(Map<String, Object> part, String path, boolean allowExtras) {
        Object kind = part.get("kind");
        if (kind != null) {
            if (!(kind instanceof String k) || !(KIND_TEXT.equals(k) || KIND_FILE.equals(k) || KIND_DATA.equals(k))) {
                throw A2aWireException.invalid(path + ".kind", "a part's kind must be text, file or data, not "
                        + A2aWireException.echo(String.valueOf(kind)));
            }
            return (String) kind;
        }
        // No kind: the one content member present says it. Two, or none, is refused.
        List<String> present = new ArrayList<>();
        for (String member : List.of(KIND_TEXT, KIND_FILE, KIND_DATA)) {
            if (part.get(member) != null) {
                present.add(member);
            }
        }
        if (present.size() != 1) {
            throw A2aWireException.invalid(path, present.isEmpty()
                    ? "a part must be a text, file or data part"
                    : "a part with no kind must have exactly one of text, file or data");
        }
        return present.get(0);
    }

    private static void noOtherContent(Map<String, Object> part, String keep, String path) {
        for (String member : List.of("text", "file", "data")) {
            if (!member.equals(keep) && part.get(member) != null) {
                throw A2aWireException.invalid(path, "a " + keep + " part must not also have " + member);
            }
        }
    }

    private static Map<String, Object> file03(Object raw, String path) {
        Map<String, Object> file = object(raw, path, "a file part must have a file object");
        unknownMembers(file, V03_FILE_MEMBERS, path);
        boolean bytes = file.get("bytes") != null;
        boolean uri = file.get("uri") != null;
        if (bytes == uri) {
            throw A2aWireException.invalid(path, "a file must have exactly one of bytes or uri");
        }
        if (bytes) {
            base64(file.get("bytes"), path + ".bytes");
        } else {
            string(file.get("uri"), path + ".uri");
        }
        optionalString(file, "mimeType", path);
        optionalString(file, "name", path);
        return file;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object raw, String path, String reason) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw A2aWireException.invalid(path, reason);
        }
        return (Map<String, Object>) map;
    }

    static void unknownMembers(Map<String, Object> object, Set<String> known, String path) {
        for (String key : object.keySet()) {
            if (!known.contains(key)) {
                throw A2aWireException.invalid(path, "unknown member " + A2aWireException.echo(key));
            }
        }
    }

    static String string(Object value, String path) {
        if (!(value instanceof String s)) {
            throw A2aWireException.invalid(path, "must be a string");
        }
        return s;
    }

    static String optionalString(Map<String, Object> object, String key, String path) {
        Object v = object.get(key);
        if (v == null) {
            return null;
        }
        if (!(v instanceof String s)) {
            throw A2aWireException.invalid(path + "." + key, "must be a string");
        }
        return s;
    }

    /** A ProtoJSON string field with no presence: {@code ""} is its default, which means unset. */
    private static String unsetIfEmpty(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** Base64 as ProtoJSON reads {@code bytes}: standard or URL-safe, with or without padding. */
    static String base64(Object value, String path) {
        String s = string(value, path);
        try {
            Base64.getDecoder().decode(s);
            return s;
        } catch (IllegalArgumentException standard) {
            try {
                Base64.getUrlDecoder().decode(s);
                return s;
            } catch (IllegalArgumentException urlSafe) {
                throw A2aWireException.invalid(path, "must be base64");
            }
        }
    }

    private static void putMetadata(Map<String, Object> out, Map<String, Object> part, String path) {
        Object metadata = part.get("metadata");
        if (metadata != null) {
            if (!(metadata instanceof Map<?, ?>)) {
                throw A2aWireException.invalid(path + ".metadata", "metadata must be an object");
            }
            out.put("metadata", metadata);
        }
    }

    static void putIfNotNull(Map<String, Object> out, String key, Object value) {
        if (value != null) {
            out.put(key, value);
        }
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        java.util.HashSet<String> out = new java.util.HashSet<>(a);
        out.addAll(b);
        return out;
    }
}
