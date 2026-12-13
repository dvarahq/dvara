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
 * how the gateway shows the authorization server that it is the party acting for the caller in a token
 * exchange. The gateway never signs an actor token of its own: it is not a token issuer.
 */
public enum UpstreamOAuthActor {

    /**
     * Client authentication only, the default: the authorization server knows the actor from the client id it
     * authenticated, and most servers write the {@code act} claim from it.
     */
    CLIENT,

    /**
     * Also send an {@code actor_token}: the gateway's own client credentials token from the same client, obtained and
     * kept like any other client credentials token.
     */
    CLIENT_CREDENTIALS_TOKEN;

    /** The value a form or file names, ignoring case; null or blank is null (the default). */
    public static UpstreamOAuthActor fromString(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The actor must be CLIENT or CLIENT_CREDENTIALS_TOKEN.");
        }
    }
}
