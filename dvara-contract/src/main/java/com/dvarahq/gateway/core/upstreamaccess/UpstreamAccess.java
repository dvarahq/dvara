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
package com.dvarahq.gateway.core.upstreamaccess;

import java.util.List;

/**
 * The answer an {@link UpstreamAccessSource} gives: the short-lived access of an upstream connected with the
 * authorization code grant, or why there is none. Plain values with no wire format, so the open gateway names no
 * channel type; the paid source turns the control plane's channel answer into one of these.
 */
public sealed interface UpstreamAccess permits UpstreamAccess.Granted, UpstreamAccess.Refused {

    /** The connection has no stored grant: nobody connected it, or it was disconnected. */
    String NOT_CONNECTED = "not_connected";

    /** The authorization server refused the renewal; someone must connect the server or agent again. */
    String INVALID_GRANT = "invalid_grant";

    /** The access source refused this gateway the access for the workspace. */
    String FORBIDDEN = "forbidden";

    /** The access could not be had now. */
    String UNAVAILABLE = "unavailable";

    /**
     * An access.
     *
     * @param accessToken the access; never logged
     * @param expiresAt   when it expires, in seconds since the epoch
     * @param scopes      the scopes it carries
     */
    record Granted(String accessToken, long expiresAt, List<String> scopes) implements UpstreamAccess {

        public Granted {
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
        }

        @Override
        public String toString() {
            return "Granted[expiresAt=" + expiresAt + ", scopes=" + scopes + "]";   // never the access
        }
    }

    /**
     * No access.
     *
     * @param reason  {@link #NOT_CONNECTED}, {@link #INVALID_GRANT}, {@link #FORBIDDEN} or {@link #UNAVAILABLE}
     * @param message plain words; never a secret, a grant or an access
     */
    record Refused(String reason, String message) implements UpstreamAccess {
    }
}
