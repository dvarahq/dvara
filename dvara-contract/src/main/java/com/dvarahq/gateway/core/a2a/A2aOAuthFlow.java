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
package com.dvarahq.gateway.core.a2a;

import java.util.Locale;

/**
 * The OAuth 2.0 flow behind an {@link A2aAuthScheme#OAUTH2} peer — the A2A v1.0
 * {@code OAuthFlows} union, which one {@code OAUTH2} value could not tell apart.
 *
 * <p>A2A v1.0 marks {@code implicit} and {@code password} deprecated ("use Authorization Code +
 * PKCE" / "use Authorization Code + PKCE or Device Code") and adds {@code deviceCode} (RFC 8628)
 * and {@code pkceRequired} on the Authorization Code flow. The two deprecated flows are kept here
 * only so a card or a stored row that names them can be <em>recognised and refused</em>; no
 * surface can register an agent with them.
 */
public enum A2aOAuthFlow {

    /** Authorization Code (card key {@code authorizationCode}); may carry {@code pkceRequired}. */
    AUTHORIZATION_CODE("authorizationCode"),
    /** Client Credentials (card key {@code clientCredentials}). */
    CLIENT_CREDENTIALS("clientCredentials"),
    /** Device Code, RFC 8628 (card key {@code deviceCode}) — new in A2A v1.0. */
    DEVICE_CODE("deviceCode"),
    /** Implicit — deprecated in A2A v1.0; recognised, never registrable. */
    IMPLICIT("implicit"),
    /** Resource Owner Password — deprecated in A2A v1.0; recognised, never registrable. */
    PASSWORD("password");

    private final String cardKey;

    A2aOAuthFlow(String cardKey) {
        this.cardKey = cardKey;
    }

    /** The flow's key inside an Agent Card's {@code flows} object. */
    public String cardKey() {
        return cardKey;
    }

    /** True for the flows A2A v1.0 deprecated: Implicit and Password. */
    public boolean deprecated() {
        return this == IMPLICIT || this == PASSWORD;
    }

    /** The flow a card key names ({@code authorizationCode}, {@code device_code}, ...), or null. */
    public static A2aOAuthFlow fromCardKey(String key) {
        if (key == null) {
            return null;
        }
        String k = key.replace("_", "").toLowerCase(Locale.ROOT);
        for (A2aOAuthFlow flow : values()) {
            if (flow.cardKey.toLowerCase(Locale.ROOT).equals(k)) {
                return flow;
            }
        }
        return null;
    }

    /**
     * Parse a stored or submitted value. Null or blank is "not set" (null); an unknown value is an
     * {@link IllegalArgumentException}, so a typo is a form error rather than a silently different flow.
     */
    public static A2aOAuthFlow parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        try {
            return valueOf(v);
        } catch (IllegalArgumentException e) {
            A2aOAuthFlow byKey = fromCardKey(value.trim());
            if (byKey != null) {
                return byKey;
            }
            throw new IllegalArgumentException("Unknown OAuth flow '" + value.trim()
                    + "'; use AUTHORIZATION_CODE, CLIENT_CREDENTIALS or DEVICE_CODE");
        }
    }

    /** Lenient read for a stored row: unknown → null (the row stays usable, as ). */
    public static A2aOAuthFlow fromStored(String value) {
        try {
            return parse(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
