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
 * The customer's identity provider that a delegated token exchange is sent to, so the token an agent or tool receives
 * is issued by that identity provider and never by the control plane.
 *
 * <p>A preset changes how the exchange is made and checked, not who is asked: the token URL is still set on the
 * {@link UpstreamOAuth} setting. {@link #tokenUrlFor(String)} gives the usual token URL for an issuer, for a page that
 * fills it in.
 *
 * <ul>
 *   <li>{@link #KEYCLOAK}, {@link #OKTA}, {@link #AUTH0}: RFC 8693 token exchange.</li>
 *   <li>{@link #ENTRA}: Microsoft Entra's on-behalf-of flow (the JWT bearer grant with
 *       {@code requested_token_use=on_behalf_of}), which needs at least one scope such as
 *       {@code api://<app>/.default}.</li>
 * </ul>
 *
 * <p>An identity provider's token often names no actor. With a preset set, an issued JWT without an {@code act}
 * claim is accepted unless the setting asks for one ({@link UpstreamOAuth#getRequireActClaim()}); the gateway still
 * records itself as the actor.
 */
public enum UpstreamOAuthIdentityProvider {

    /** Keycloak: RFC 8693 standard token exchange. The issuer is the realm URL. */
    KEYCLOAK,

    /** Okta: RFC 8693 token exchange. The issuer is the authorization server URL. */
    OKTA,

    /** Auth0: RFC 8693 custom token exchange. The issuer is the tenant URL. */
    AUTH0,

    /** Microsoft Entra ID: the on-behalf-of flow. The issuer is the tenant id or domain. */
    ENTRA;

    /** whether this identity provider uses the on-behalf-of flow instead of RFC 8693. */
    public boolean usesOnBehalfOf() {
        return this == ENTRA;
    }

    /**
     * The usual token URL for an issuer: the realm URL for Keycloak, the authorization server URL for Okta, the tenant
     * URL for Auth0, the tenant id or domain for Entra. Null when the issuer is blank.
     */
    public String tokenUrlFor(String issuer) {
        if (issuer == null || issuer.isBlank()) {
            return null;
        }
        String base = issuer.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return switch (this) {
            case KEYCLOAK -> base + "/protocol/openid-connect/token";
            case OKTA -> base + "/v1/token";
            case AUTH0 -> base + "/oauth/token";
            case ENTRA -> "https://login.microsoftonline.com/"
                    + base.replaceFirst("(?i)^https://login\\.microsoftonline\\.com/", "").replaceAll("/.*$", "")
                    + "/oauth2/v2.0/token";
        };
    }

    /** The preset for a name, ignoring case; null when blank or unknown. */
    public static UpstreamOAuthIdentityProvider of(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
