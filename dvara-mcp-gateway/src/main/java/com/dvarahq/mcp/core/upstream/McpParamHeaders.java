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
package com.dvarahq.mcp.core.upstream;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The header values a 2026-07-28 client sends to an MCP server over Streamable HTTP.
 *
 * <p>The revision mirrors parts of the body into headers so that a load balancer or gateway can route on them:
 * {@code Mcp-Name}, and {@code Mcp-Param-{name}} for each tool parameter whose schema carries {@code x-mcp-header}.
 * "While the use of {@code x-mcp-header} is optional for servers, clients MUST support this feature." A value that is
 * not plain, header-safe ASCII is sent in the Base64 form {@code =?base64?...?=}.
 *
 * <p>A tool whose {@code x-mcp-header} breaks the rules "MUST" be left out of {@code tools/list} by an HTTP client.
 * {@link #invalid} says why one is broken, so tool sync can leave it out and log the reason.
 *
 * <p>The same rules, read the other way, check a call that reaches {@code /mcp}: {@link #mismatch} says why
 * the {@code Mcp-Param-*} headers a client sent do not agree with the body.
 */
public final class McpParamHeaders {

    static final String PARAM_PREFIX = "Mcp-Param-";
    static final String EXTENSION = "x-mcp-header";

    private static final String BASE64_PREFIX = "=?base64?";
    private static final String BASE64_SUFFIX = "?=";
    /** JavaScript's safe integer range, which the revision holds an integer header value to. */
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    /** RFC 9110 {@code tchar}, beside letters and digits. */
    private static final String TCHAR_SYMBOLS = "!#$%&'*+-.^_`|~";
    /** The longest header value checked; a longer one is refused before it is decoded. */
    static final int MAX_VALUE_CHARS = 8192;
    private static final Set<String> HEADER_TYPES = Set.of("string", "integer", "boolean");
    /** Schema keywords whose subschemas are not reachable through {@code properties} alone. */
    private static final Set<String> NESTED_KEYWORDS = Set.of("items", "prefixItems", "additionalItems", "contains",
            "additionalProperties", "patternProperties", "propertyNames", "unevaluatedProperties",
            "unevaluatedItems", "oneOf", "anyOf", "allOf", "not", "if", "then", "else", "$defs", "definitions",
            "dependentSchemas");

    private McpParamHeaders() {
    }

    /**
     * A value as a header carries it: unchanged when it is printable ASCII with no space at either end, else
     * {@code =?base64?<UTF-8 Base64>?=}. A plain value that looks like the Base64 form is encoded too, so it cannot be
     * read as one.
     */
    static String encode(String value) {
        if (value == null) {
            return null;
        }
        boolean safe = !value.isEmpty() && value.equals(value.strip())
                && !(value.startsWith(BASE64_PREFIX) && value.endsWith(BASE64_SUFFIX));
        for (int i = 0; safe && i < value.length(); i++) {
            char c = value.charAt(i);
            safe = c >= 0x20 && c <= 0x7E;
        }
        return safe ? value
                : BASE64_PREFIX + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))
                + BASE64_SUFFIX;
    }

    /**
     * Why a tool's input schema breaks the {@code x-mcp-header} rules, or {@code null} when it keeps them (or has
     * none). The rules: a non-empty RFC 9110 token, unique ignoring case, on a {@code string}, {@code integer} or
     * {@code boolean} property, reachable from the root through {@code properties} keys only.
     */
    static String invalid(Map<?, ?> inputSchema) {
        if (inputSchema == null) {
            return null;
        }
        Set<String> seen = new HashSet<>();
        return check(inputSchema, true, seen);
    }

    private static String check(Map<?, ?> schema, boolean reachable, Set<String> seen) {
        if (schema.containsKey(EXTENSION)) {
            if (!reachable) {
                return EXTENSION + " is on a property that is not reached through properties alone";
            }
            if (!(schema.get(EXTENSION) instanceof String name) || name.isEmpty()) {
                return EXTENSION + " must be a non-empty string";
            }
            if (!token(name)) {
                return EXTENSION + " '" + name + "' is not a valid header name";
            }
            if (!seen.add(name.toLowerCase(Locale.ROOT))) {
                return EXTENSION + " '" + name + "' is used twice";
            }
            if (!(schema.get("type") instanceof String type) || !HEADER_TYPES.contains(type)) {
                return EXTENSION + " '" + name + "' is on a property that is not a string, integer or boolean";
            }
        }
        for (Map.Entry<?, ?> e : schema.entrySet()) {
            String key = String.valueOf(e.getKey());
            if ("properties".equals(key) && e.getValue() instanceof Map<?, ?> properties) {
                for (Object property : properties.values()) {
                    if (property instanceof Map<?, ?> p) {
                        String reason = check(p, reachable, seen);
                        if (reason != null) {
                            return reason;
                        }
                    }
                }
            } else if (NESTED_KEYWORDS.contains(key) || "$ref".equals(key)) {
                String reason = checkNested(e.getValue(), seen);
                if (reason != null) {
                    return reason;
                }
            }
        }
        return null;
    }

    private static String checkNested(Object value, Set<String> seen) {
        if (value instanceof Map<?, ?> m) {
            // A map of subschemas ($defs, patternProperties) or one subschema: both are walked as unreachable.
            String reason = check(m, false, seen);
            if (reason != null) {
                return reason;
            }
            for (Object nested : m.values()) {
                if (nested instanceof Map<?, ?> n) {
                    reason = check(n, false, seen);
                    if (reason != null) {
                        return reason;
                    }
                }
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                String reason = checkNested(item, seen);
                if (reason != null) {
                    return reason;
                }
            }
        }
        return null;
    }

    private static boolean token(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || TCHAR_SYMBOLS.indexOf(c) >= 0;
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * The {@code Mcp-Param-*} headers for a call: for each property marked {@code x-mcp-header}, the value at its
     * path in the arguments. A value that is absent or {@code null} sends no header. A schema that breaks the rules
     * sends none: such a tool is left out of the catalog.
     */
    static Map<String, String> forCall(Map<?, ?> inputSchema, Map<?, ?> arguments) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (inputSchema == null || arguments == null || invalid(inputSchema) != null) {
            return headers;
        }
        collect(inputSchema, arguments, new ArrayList<>(), headers);
        return headers;
    }

    private static void collect(Map<?, ?> schema, Object instance, List<String> path, Map<String, String> headers) {
        if (schema.get(EXTENSION) instanceof String name) {
            String value = text(instance);
            if (value != null) {
                headers.put(PARAM_PREFIX + name, encode(value));
            }
        }
        if (schema.get("properties") instanceof Map<?, ?> properties && instance instanceof Map<?, ?> object) {
            for (Map.Entry<?, ?> e : properties.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> property && object.containsKey(e.getKey())) {
                    path.add(String.valueOf(e.getKey()));
                    collect(property, object.get(e.getKey()), path, headers);
                    path.removeLast();
                }
            }
        }
    }

    /** A primitive argument as the revision writes it in a header; {@code null} for none or a non-primitive. */
    private static String text(Object value) {
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Boolean b) {
            return b ? "true" : "false";
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (d == Math.rint(d) && Math.abs(d) <= MAX_SAFE_INTEGER) {
                return Long.toString(n.longValue());
            }
            return null;
        }
        return null;
    }

    /**
     * Why the {@code Mcp-Param-*} headers of a {@code tools/call} do not agree with its arguments, or {@code null} when
     * they agree. {@code headers} gives every value sent under a header name (names ignore case, as HTTP's
     * do). For each property the schema marks:
     * <ul>
     *   <li>a value in the arguments needs its header, sent once, with characters a header value may carry, decoded
     *       when it is Base64, and equal to the value (an integer is compared as a number, so {@code 42.0} equals
     *       {@code 42}). When {@code requireHeaders} is false (the older revisions, where the headers are optional) a
     *       header that is not sent is not checked;</li>
     *   <li>no value (absent or {@code null}) expects no header, and one that is sent anyway is refused: it would say
     *       something the body does not.</li>
     * </ul>
     * A header no property marks is ignored, as the specification says. A schema that breaks the rules is not
     * checked: such a tool is left out of {@code tools/list}, so no client mirrors it. The reason names the header,
     * never its value, because arguments can carry personal data.
     */
    public static String mismatch(Map<?, ?> inputSchema, Map<?, ?> arguments,
                                  Function<String, List<String>> headers, boolean requireHeaders) {
        if (inputSchema == null || invalid(inputSchema) != null) {
            return null;
        }
        List<Marked> marked = new ArrayList<>();
        mark(inputSchema, new ArrayList<>(), marked);
        for (Marked m : marked) {
            String header = PARAM_PREFIX + m.name();
            Object value = valueAt(arguments, m.path());
            List<String> sent = headers.apply(header);
            sent = sent == null ? List.of() : sent;
            if (sent.size() > 1) {
                return "The " + header + " header is sent more than once.";
            }
            String raw = sent.isEmpty() ? null : sent.getFirst().strip();
            if (value == null) {
                if (raw != null) {
                    return "The " + header + " header is sent, but the body has no value for " + m.pathText() + ".";
                }
                continue;
            }
            if (raw == null) {
                if (requireHeaders) {
                    return "The " + header + " header is missing; the body has a value for " + m.pathText() + ".";
                }
                continue;
            }
            if (raw.length() > MAX_VALUE_CHARS) {
                return "The " + header + " header is longer than " + MAX_VALUE_CHARS + " characters.";
            }
            if (!headerSafe(raw)) {
                return "The " + header + " header has characters a header value may not carry; such a value is sent"
                        + " as " + BASE64_PREFIX + "..." + BASE64_SUFFIX + ".";
            }
            String decoded = decode(raw);
            if (decoded == null) {
                return "The " + header + " header is not valid: its " + BASE64_PREFIX + "..." + BASE64_SUFFIX
                        + " value does not decode.";
            }
            if (!matches(decoded, value)) {
                return "The " + header + " header does not match the body's value for " + m.pathText() + ".";
            }
        }
        return null;
    }

    /**
     * A header value as sent, or decoded when it has MCP's Base64 form {@code =?base64?...?=}; {@code null} when that
     * form is not valid Base64 of UTF-8 text. Stricter than the JDK's decoder, which accepts a value whose padding is
     * missing: the conformance suite's {@code ServerRejectsInvalidBase64Padding} requires a refusal.
     */
    public static String decode(String value) {
        if (value == null || !value.startsWith(BASE64_PREFIX) || !value.endsWith(BASE64_SUFFIX)
                || value.length() < BASE64_PREFIX.length() + BASE64_SUFFIX.length()) {
            return value;
        }
        String encoded = value.substring(BASE64_PREFIX.length(), value.length() - BASE64_SUFFIX.length());
        if (encoded.length() % 4 != 0) {
            return null;
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (IllegalArgumentException | CharacterCodingException e) {
            return null;
        }
    }

    /** A property marked {@code x-mcp-header}: its header name and its path of {@code properties} keys. */
    private record Marked(String name, List<String> path) {
        String pathText() {
            return String.join(".", path);
        }
    }

    private static void mark(Map<?, ?> schema, List<String> path, List<Marked> out) {
        if (schema.get(EXTENSION) instanceof String name) {
            out.add(new Marked(name, Collections.unmodifiableList(new ArrayList<>(path))));
        }
        if (schema.get("properties") instanceof Map<?, ?> properties) {
            for (Map.Entry<?, ?> e : properties.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> property) {
                    path.add(String.valueOf(e.getKey()));
                    mark(property, path, out);
                    path.removeLast();
                }
            }
        }
    }

    /** The value at a path of object keys, or {@code null} when a step is missing or not an object. */
    private static Object valueAt(Map<?, ?> arguments, List<String> path) {
        Object current = arguments;
        for (String key : path) {
            if (!(current instanceof Map<?, ?> object)) {
                return null;
            }
            current = object.get(key);
        }
        return current;
    }

    /** Visible ASCII, space and tab: what RFC 9110 allows in a field value, and so in a plain one here. */
    private static boolean headerSafe(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(c >= 0x20 && c <= 0x7E || c == '\t')) {
                return false;
            }
        }
        return true;
    }

    /** A decoded header against the body's value, by the value's JSON type. */
    private static boolean matches(String header, Object value) {
        if (value instanceof String s) {
            return header.equals(s);
        }
        if (value instanceof Boolean b) {
            return header.equals(b ? "true" : "false");
        }
        if (value instanceof Number n) {
            // The specification asks for a numeric comparison: 42.0 and 42 are equal.
            try {
                return new BigDecimal(header).compareTo(new BigDecimal(n.toString())) == 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }
}
