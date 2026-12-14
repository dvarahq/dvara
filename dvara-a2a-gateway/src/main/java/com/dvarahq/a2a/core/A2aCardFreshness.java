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
package com.dvarahq.a2a.core;

import org.springframework.http.HttpHeaders;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * How long a peer's Agent Card may be used, read from the peer's HTTP caching headers (A2A v1.0.1 §8.6.2:
 * clients SHOULD honour RFC 9111).
 *
 * <p>The peer says how long; the gateway bounds it. A peer's {@code max-age} is cut to a ceiling, so a peer cannot
 * keep a rotated or withdrawn card in the gateway for a month, and raised to a floor, so {@code max-age=0} or
 * {@code no-cache} cannot turn every hop into a fetch. A peer that sends nothing gets the configured default
 * (§8.6.2: a client MAY apply its own default), cut to the same ceiling.
 *
 * <p>What is read, as RFC 9111 §4.2.1 orders it: {@code Cache-Control: max-age} (less the {@code Age} header), else
 * {@code Expires} less {@code Date}. {@code no-store} and {@code no-cache} mean "do not reuse without asking", which
 * here is the floor. {@code no-store} also means no validators are kept. A {@code max-age} or {@code Expires} that
 * cannot be read counts as already expired (RFC 9111 §5.2.1.1, §5.3).
 */
public final class A2aCardFreshness {

    /**
     * How long the card is fresh, and whether its validators may be kept.
     *
     * @param seconds  the bounded lifetime
     * @param fromPeer whether the peer's headers decided it (false: the configured default)
     * @param store    false when the peer said {@code no-store}: the gateway keeps the card it must govern on, but no
     *                 {@code ETag} or {@code Last-Modified} to ask with
     */
    public record Lifetime(long seconds, boolean fromPeer, boolean store) {
    }

    private A2aCardFreshness() {
    }

    /**
     * The bounded lifetime of a card the peer answered with these headers.
     *
     * @param headers    the peer's response headers (a 200 or a 304)
     * @param defaultTtl {@code a2a.discovery.card-ttl-seconds}, used when the peer sends no freshness
     * @param floor      the shortest time a peer may ask for
     * @param ceiling    the longest time any card is kept fresh
     * @return the lifetime; {@code fromPeer} false when the headers say nothing about freshness
     */
    public static Lifetime of(HttpHeaders headers, long defaultTtl, long floor, long ceiling) {
        long top = Math.max(0, ceiling);
        long bottom = Math.min(Math.max(0, floor), top);
        Long peer = peerSeconds(headers);
        boolean store = !directive(headers, "no-store");
        if (peer == null) {
            return new Lifetime(Math.min(Math.max(0, defaultTtl), top), false, store);
        }
        return new Lifetime(Math.max(bottom, Math.min(peer, top)), true, store);
    }

    /** The peer's own freshness in seconds, before any bound; null when it sends none. */
    static Long peerSeconds(HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        if (directive(headers, "no-store") || directive(headers, "no-cache")) {
            return 0L;
        }
        String maxAge = directiveValue(headers, "max-age");
        if (maxAge != null) {
            long age = age(headers);
            try {
                return Math.max(0, Long.parseLong(stripQuotes(maxAge)) - age);
            } catch (NumberFormatException e) {
                return 0L;
            }
        }
        String expires = headers.getFirst(HttpHeaders.EXPIRES);
        if (expires != null) {
            Instant at = httpDate(expires);
            if (at == null) {
                return 0L;
            }
            Instant date = httpDate(headers.getFirst(HttpHeaders.DATE));
            Instant now = date != null ? date : Instant.now();
            return Math.max(0, at.getEpochSecond() - now.getEpochSecond() - age(headers));
        }
        return null;
    }

    private static long age(HttpHeaders headers) {
        String value = headers.getFirst("Age");
        if (value == null) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean directive(HttpHeaders headers, String name) {
        for (String token : directives(headers)) {
            String key = token.contains("=") ? token.substring(0, token.indexOf('=')).trim() : token;
            if (key.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static String directiveValue(HttpHeaders headers, String name) {
        for (String token : directives(headers)) {
            int eq = token.indexOf('=');
            if (eq > 0 && token.substring(0, eq).trim().equalsIgnoreCase(name)) {
                return token.substring(eq + 1).trim();
            }
        }
        return null;
    }

    private static java.util.List<String> directives(HttpHeaders headers) {
        java.util.List<String> out = new java.util.ArrayList<>();
        java.util.List<String> values = headers.get(HttpHeaders.CACHE_CONTROL);
        if (values != null) {
            for (String value : values) {
                for (String token : value.split(",")) {
                    if (!token.isBlank()) {
                        out.add(token.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return out;
    }

    private static String stripQuotes(String value) {
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1) : value;
    }

    private static Instant httpDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
