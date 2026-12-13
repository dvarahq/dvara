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
package com.dvarahq.gateway.core.attribution;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The end user and tags a caller names on an MCP tool call or an A2A hop, read one way on both planes.
 *
 * <p>The LLM plane already takes these: the chat request's {@code user} field and {@code metadata.tags}, recorded on
 * the cost row as tags, with {@code X-Session-Id} as {@code session}. This class gives MCP and A2A the same shape, so
 * one tag value adds up across all three planes:</p>
 * <ul>
 *   <li>headers {@value #END_USER_HEADER} (one id) and {@value #TAGS_HEADER} ({@code key=value} pairs, comma
 *       separated), on any MCP or A2A request;</li>
 *   <li>the protocol's own field: MCP {@code params._meta}, A2A {@code params.metadata} or
 *       {@code params.message.metadata}, under {@value #META_END_USER} (a string) and {@value #META_TAGS} (an object of
 *       text, number or boolean values).</li>
 * </ul>
 *
 * <p>A header wins over the protocol field for the same key. The values are what the caller asserts: they attribute
 * cost and usage and a policy may test them, but they never authenticate anyone. Each is bounded and its characters
 * checked, so a caller cannot grow a row, an audit payload or a counter cell without limit; a value that fails is
 * refused, never silently dropped, so a caller learns its attribution was not recorded.</p>
 *
 * @param endUser the caller's end-user id, or null
 * @param tags    the caller's tags, never null, at most {@value #MAX_TAGS}
 */
public record CallerAttribution(String endUser, Map<String, String> tags) {

    /** The header naming the caller's end user. */
    public static final String END_USER_HEADER = "X-Dvara-End-User";
    /** The header carrying the caller's tags, {@code key=value} pairs separated by commas. */
    public static final String TAGS_HEADER = "X-Dvara-Tags";
    /** The {@code _meta} / {@code metadata} key naming the end user. */
    public static final String META_END_USER = "dvarahq.com/end_user";
    /** The {@code _meta} / {@code metadata} key carrying the tags. */
    public static final String META_TAGS = "dvarahq.com/tags";

    /** The tag the end user is recorded under, as the LLM plane records the chat request's {@code user}. */
    public static final String USER_TAG = "user";
    /** The tag {@code X-Session-Id} is recorded under, as on the LLM plane. */
    public static final String SESSION_TAG = "session";

    public static final int MAX_TAGS = 16;
    public static final int MAX_KEY_LENGTH = 64;
    public static final int MAX_VALUE_LENGTH = 128;

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{1," + MAX_KEY_LENGTH + "}");
    /** Letters, digits and {@code _ . : @ + / = -}: room for an opaque id, a UUID or an email, nothing that breaks a log. */
    private static final Pattern VALUE = Pattern.compile("[A-Za-z0-9_.:@+/=-]{1," + MAX_VALUE_LENGTH + "}");

    /** No end user and no tags. */
    public static final CallerAttribution NONE = new CallerAttribution(null, Map.of());

    public CallerAttribution {
        tags = tags == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(tags));
    }

    /** True when the caller named neither an end user nor a tag. */
    public boolean isEmpty() {
        return endUser == null && tags.isEmpty();
    }

    /**
     * Reads the headers and the protocol field.
     *
     * @param endUserHeader the {@value #END_USER_HEADER} header, or null
     * @param tagsHeader    the {@value #TAGS_HEADER} header, or null
     * @param meta          the request's {@code _meta} or {@code metadata} object, or null; only the two
     *                      {@code dvarahq.com/} keys are read
     * @throws InvalidAttributionException when a value is malformed, too long, or there are too many tags
     */
    public static CallerAttribution parse(String endUserHeader, String tagsHeader, Map<?, ?> meta) {
        String endUser = blankToNull(endUserHeader);
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsHeader != null && !tagsHeader.isBlank()) {
            for (String pair : tagsHeader.split(",")) {
                if (pair.isBlank()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    throw new InvalidAttributionException(TAGS_HEADER + " must be key=value pairs separated by commas");
                }
                put(tags, pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        if (meta != null) {
            Object metaUser = meta.get(META_END_USER);
            if (metaUser != null) {
                if (!(metaUser instanceof String s)) {
                    throw new InvalidAttributionException(META_END_USER + " must be a string");
                }
                if (endUser == null) {
                    endUser = blankToNull(s);
                }
            }
            Object metaTags = meta.get(META_TAGS);
            if (metaTags != null) {
                if (!(metaTags instanceof Map<?, ?> raw)) {
                    throw new InvalidAttributionException(META_TAGS + " must be an object");
                }
                for (var e : raw.entrySet()) {
                    Object v = e.getValue();
                    if (!(e.getKey() instanceof String key)
                            || !(v instanceof String || v instanceof Number || v instanceof Boolean)) {
                        throw new InvalidAttributionException(
                                META_TAGS + " values must be text, numbers or booleans");
                    }
                    if (!tags.containsKey(key)) {   // the header wins for the same key
                        put(tags, key, v.toString());
                    }
                }
            }
        }
        if (endUser != null && !VALUE.matcher(endUser).matches()) {
            throw new InvalidAttributionException("The end user id must be 1 to " + MAX_VALUE_LENGTH
                    + " letters, digits or _ . : @ + / = -");
        }
        if (tags.size() > MAX_TAGS) {
            throw new InvalidAttributionException("At most " + MAX_TAGS + " tags are accepted, not " + tags.size());
        }
        return endUser == null && tags.isEmpty() ? NONE : new CallerAttribution(endUser, tags);
    }

    private static void put(Map<String, String> tags, String key, String value) {
        if (!KEY.matcher(key).matches()) {
            throw new InvalidAttributionException("A tag key must be 1 to " + MAX_KEY_LENGTH
                    + " letters, digits or _ . : -");
        }
        if (!VALUE.matcher(value).matches()) {
            throw new InvalidAttributionException("The value of tag '" + key + "' must be 1 to " + MAX_VALUE_LENGTH
                    + " letters, digits or _ . : @ + / = -");
        }
        tags.put(key, value);
    }

    /**
     * The tags recorded for the call, the shape the LLM plane writes on its cost row: the caller's tags, plus the end
     * user as {@value #USER_TAG} and the session as {@value #SESSION_TAG}, a tag the caller set winning. Null when
     * there are none, as on the cost row.
     */
    public Map<String, String> recordedTags(String sessionId) {
        Map<String, String> out = new LinkedHashMap<>(tags);
        if (endUser != null) {
            out.putIfAbsent(USER_TAG, endUser);
        }
        String session = blankToNull(sessionId);
        if (session != null) {
            out.putIfAbsent(SESSION_TAG, session);
        }
        return out.isEmpty() ? null : Map.copyOf(out);
    }

    /**
     * Puts {@code end_user} and {@code tags} (the recorded tags) on an audit payload, the same two fields on every
     * plane's event; nothing when the call carries none.
     */
    public static void putOnAudit(Map<String, Object> payload, CallerAttribution attribution, String sessionId) {
        CallerAttribution a = attribution != null ? attribution : NONE;
        if (a.endUser() != null) {
            payload.put("end_user", a.endUser());
        }
        Map<String, String> recorded = a.recordedTags(sessionId);
        if (recorded != null) {
            payload.put("tags", recorded);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** A caller's end user or tags that cannot be accepted; the message says which and why. */
    public static final class InvalidAttributionException extends IllegalArgumentException {
        public InvalidAttributionException(String message) {
            super(message);
        }
    }
}
