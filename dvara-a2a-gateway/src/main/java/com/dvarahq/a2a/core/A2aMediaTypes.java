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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import org.springframework.http.MediaType;

import java.util.Locale;

/**
 * The media types of the A2A plane. See {@code docs/adr/A2A-VERSION-POLICY.md} § 7.
 *
 * <p>A2A v1.0.1 ties the body's media type to the <b>binding</b>, not the version. The JSON-RPC binding uses
 * {@code application/json} for requests and responses (§9.1). The HTTP+JSON/REST binding SHOULD use
 * {@code application/a2a+json} (§11.1), the type §14.1.1 registers "for the HTTP+JSON/REST binding". Both stream as
 * {@code text/event-stream}. The spec sets no rule for {@code Accept} and no error for an unsupported body type.
 *
 * <p>The plane serves the JSON-RPC binding (it calls HTTP+JSON peers too). It accepts both JSON types on every route that reads a body, answers
 * {@code application/json} (or {@code application/a2a+json} to a caller that accepts only that), and sends each peer
 * the type of the binding chosen for it.
 */
public final class A2aMediaTypes {

    /** The type §14.1.1 registers. */
    public static final String A2A_JSON_VALUE = "application/a2a+json";

    public static final MediaType A2A_JSON = MediaType.parseMediaType(A2A_JSON_VALUE);

    /** What a hop accepts back from a peer that answers JSON: either type, whichever binding it chose. */
    public static final String JSON_ACCEPT = MediaType.APPLICATION_JSON_VALUE + ", " + A2A_JSON_VALUE;

    /** The longest type text written to a log line or a hop record. */
    private static final int MAX_RECORDED = 80;

    private A2aMediaTypes() {
    }

    /**
     * The type a request to this peer is sent with: the one of the binding chosen for it. JSON-RPC is
     * {@code application/json} for 0.3 and 1.0 alike; HTTP+JSON is {@link #A2A_JSON}.
     */
    public static MediaType peerContentType(A2aAgent agent) {
        return com.dvarahq.gateway.core.a2a.A2aPeerProtocol.HTTP_JSON.equals(A2aProtocolVersions.peerBinding(agent))
                ? A2A_JSON : MediaType.APPLICATION_JSON;
    }

    /** Whether a {@code Content-Type} is one of the two A2A JSON types, parameters such as {@code charset} aside. */
    public static boolean isJson(String contentType) {
        String base = base(contentType);
        return MediaType.APPLICATION_JSON_VALUE.equals(base) || A2A_JSON_VALUE.equals(base);
    }

    /** Whether a {@code Content-Type} is an event stream, parameters aside. */
    public static boolean isEventStream(String contentType) {
        return MediaType.TEXT_EVENT_STREAM_VALUE.equals(base(contentType));
    }

    /**
     * A peer's {@code Content-Type} as it is recorded: the type without its parameters, lower case, cut to
     * {@value #MAX_RECORDED} characters, and only the characters a media type may hold. It is the peer's text, so it
     * is never written as it came.
     */
    public static String recorded(String contentType) {
        String base = base(contentType);
        if (base.isEmpty()) {
            return "none";
        }
        String safe = base.replaceAll("[^a-z0-9!#$&^_.+\\-/]", "?");
        return safe.length() > MAX_RECORDED ? safe.substring(0, MAX_RECORDED) : safe;
    }

    private static String base(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semi = contentType.indexOf(';');
        return (semi >= 0 ? contentType.substring(0, semi) : contentType).trim().toLowerCase(Locale.ROOT);
    }
}
