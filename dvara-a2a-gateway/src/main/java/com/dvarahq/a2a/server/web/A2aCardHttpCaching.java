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
package com.dvarahq.a2a.server.web;

import com.dvarahq.a2a.core.A2aProtocolVersions;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * The HTTP caching headers of the Agent Card the gateway serves (A2A v1.0.1 §8.6.1).
 *
 * <ul>
 *   <li>{@code ETag}: strong, a SHA-256 of the exact bytes sent (§8.6.1 allows "a hash of the card content"). Not
 *       the card's {@code version}: two workspaces see the same peer version with different skills.</li>
 *   <li>{@code Cache-Control}: {@code private}, because the card is built for one caller, never for a shared cache;
 *       {@code max-age} from {@code a2a.discovery.served-card-max-age-seconds}, or {@code no-cache} at 0.</li>
 *   <li>{@code Vary}: the headers that pick the card or its error shape.</li>
 * </ul>
 * No {@code Last-Modified}: §8.6.1 makes it optional, and the gateway's card changes when governance changes, not
 * only when the peer's does, so no single time describes it.
 */
final class A2aCardHttpCaching {

    /** The request headers the served card, or its error, depends on. */
    static final String VARY = "Authorization, " + A2aController.DELEGATED_HEADER + ", " + A2aProtocolVersions.HEADER;

    private A2aCardHttpCaching() {
    }

    /** A quoted, strong entity tag for these bytes. */
    static String etag(byte[] body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
            return "\"" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + "\"";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String cacheControl(long maxAgeSeconds) {
        return maxAgeSeconds > 0 ? "private, max-age=" + maxAgeSeconds : "private, no-cache";
    }

    /**
     * Whether {@code If-None-Match} names this tag. RFC 9110 §13.1.2: {@code *} matches any current card, and the
     * comparison is weak, so a {@code W/} prefix the caller kept is ignored.
     */
    static boolean matches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        String wanted = opaque(etag);
        for (String candidate : ifNoneMatch.split(",")) {
            String tag = candidate.trim();
            if (tag.equals("*") || opaque(tag).equals(wanted)) {
                return true;
            }
        }
        return false;
    }

    private static String opaque(String tag) {
        return tag.startsWith("W/") ? tag.substring(2) : tag;
    }
}
