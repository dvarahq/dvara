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
package com.dvarahq.gateway.core.oauth;

import java.util.Locale;

/**
 * How the gateway proves who it is to a token endpoint, RFC 6749 section 2.3.1.
 */
public enum UpstreamOAuthClientAuth {

    /** {@code Authorization: Basic} with the client id and secret. The default, and what RFC 6749 asks servers to accept. */
    CLIENT_SECRET_BASIC,

    /** {@code client_id} and {@code client_secret} in the form body, for servers that do not accept Basic. */
    CLIENT_SECRET_POST;

    /** The value a form or file names, ignoring case; null or blank is null (the default, Basic). */
    public static UpstreamOAuthClientAuth fromString(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Client authentication must be CLIENT_SECRET_BASIC or CLIENT_SECRET_POST.");
        }
    }
}
