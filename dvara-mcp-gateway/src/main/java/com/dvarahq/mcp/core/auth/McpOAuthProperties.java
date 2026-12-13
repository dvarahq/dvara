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
package com.dvarahq.mcp.core.auth;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * OAuth 2.1 resource-server settings for the MCP plane (MCP 2026-07-28 authorization).
 *
 * <p><b>Off by default.</b> With {@code enabled=false} the plane authenticates exactly as it did
 * before: a DVARA API key in {@code Authorization: Bearer}. Turning it on adds OAuth access tokens
 * from the configured authorization servers alongside API keys (unless {@link #apiKeysEnabled} is
 * turned off), serves RFC 9728 protected-resource metadata, and adds {@code WWW-Authenticate}
 * challenges to 401 and 403 responses.
 *
 * <p>A token is accepted only when all of these hold: it is a signed JWT whose {@code iss} is
 * <em>exactly</em> one of {@link #authorizationServers}' issuers (no normalisation, RFC 9207's
 * simple string comparison); its signature verifies against <em>that</em> issuer's keys; its
 * {@code aud} names {@link #resource} (RFC 8707); it is inside its {@code exp}/{@code nbf} window;
 * and it names a workspace.
 */
@Getter
@Setter
@ConfigurationProperties("dvara.mcp-gateway.oauth")
public class McpOAuthProperties {

    /** Accept OAuth access tokens on the MCP plane and publish protected-resource metadata. */
    private boolean enabled = false;

    /**
     * This gateway's canonical MCP resource URI (RFC 8707 / RFC 9728 {@code resource}), e.g.
     * {@code https://mcp.example.com/mcp}. A token's {@code aud} must name it. Required when
     * enabled.
     */
    private String resource;

    /** Human-readable name published as {@code resource_name}. */
    private String resourceName = "DVARA MCP gateway";

    /** The authorization servers whose tokens are accepted. At least one when enabled. */
    private List<AuthorizationServer> authorizationServers = new ArrayList<>();

    /** The claim naming the caller's workspace, unless the issuer is bound to one workspace. */
    private String workspaceClaim = "dvara_workspace";

    /**
     * The claim holding the caller's groups, as Okta and most identity providers send them: a list of names
     * (a single name or a space- or comma-separated string is read too). Offered to MCP policy as
     * {@code context.auth.groups}. Only from a token the gateway verified.
     */
    private String groupsClaim = "groups";

    /** Published as {@code scopes_supported} and challenged on a missing token. */
    private List<String> scopesSupported = new ArrayList<>(List.of("mcp:read", "mcp:call"));

    /**
     * A token must carry the scope an operation needs ({@code mcp:read} or {@code mcp:call}). Unlike
     * an API key, a token with no scopes is not unrestricted: an authorization server that issues
     * unscoped tokens would otherwise hand out full access by omission.
     */
    private boolean enforceScopes = true;

    /** Keep accepting DVARA API keys on the MCP plane when OAuth is on. */
    private boolean apiKeysEnabled = true;

    /**
     * Refuse an authorization server whose discovered metadata does not advertise PKCE with
     * {@code S256} in {@code code_challenge_methods_supported}. MCP clients must refuse such a
     * server anyway; the gateway refuses to advertise it, so the failure shows up in the gateway's
     * log rather than in every client. Only applies when keys are discovered from the issuer
     * (no {@code jwk-set-uri}).
     */
    private boolean requirePkce = true;

    /** Leeway on {@code exp} and {@code nbf}. */
    private Duration clockSkew = Duration.ofSeconds(60);

    /** Timeout for fetching authorization-server metadata and keys. */
    private Duration metadataTimeout = Duration.ofSeconds(5);

    /** Which OAuth clients may call the MCP plane. */
    private Clients clients = new Clients();

    /**
     * Client identity posture (MCP 2026-07-28 <i>Client Registration</i>). The client is the one the
     * token was issued to; see {@link McpClientIdentity} for how it is classified.
     */
    @Getter
    @Setter
    public static class Clients {

        /**
         * Client identifiers allowed to call, exactly as the token names them — pre-registered ids and
         * Client ID Metadata Document URLs. An entry that is an https URL ending in {@code /} allows every
         * metadata document under that path on that host, e.g. {@code https://clients.example.com/mcp/}.
         * Empty allows any client the authorization server issued a token to.
         */
        private List<String> allowed = new ArrayList<>();

        /**
         * Refuse any client that is not a Client ID Metadata Document and not in {@link #allowed}: that is,
         * every dynamically registered client, now rather than at {@link #dcrSunset}.
         */
        private boolean requireMetadataDocument = false;

        /**
         * The day after which a client that is neither a metadata document nor allow-listed — presumed
         * dynamically registered, which MCP 2026-07-28 deprecates — is refused. Until then it is accepted,
         * logged once as deprecated, and recorded as such on every call. Unset: accepted indefinitely.
         */
        private java.time.LocalDate dcrSunset;
    }

    @Getter
    @Setter
    public static class AuthorizationServer {

        /** The issuer identifier, compared to a token's {@code iss} character for character. */
        private String issuer;

        /**
         * The issuer's JWK Set. When blank, it is discovered from the issuer's RFC 8414 / OpenID
         * metadata, whose {@code issuer} must equal {@link #issuer} exactly.
         */
        private String jwkSetUri;

        /**
         * Bind every token from this issuer to one workspace, instead of reading the workspace claim.
         * A token that also carries the claim with a different workspace is refused.
         */
        private String workspace;

        /**
         * Audiences accepted from this issuer besides {@link #resource}. Entra ID's v2 access tokens name the
         * API application's client id, never a URI, so that id goes here. Empty accepts the resource only.
         */
        private List<String> audiences = new ArrayList<>();

        /**
         * The claims that hold this issuer's scopes or roles, read with {@link #scopeMappings}. A name with
         * dots is a path into nested claims ({@code realm_access.roles}). Empty reads {@code scope} and {@code scp}
         * with no mapping, as before.
         */
        private List<String> scopeClaims = new ArrayList<>();

        /** A value this issuer puts in a scope claim, and the plane scope it grants ({@code MCP.Read: mcp:read}). */
        private java.util.Map<String, String> scopeMappings = new java.util.LinkedHashMap<>();

        /** The claim naming the workspace for this issuer; blank uses {@link McpOAuthProperties#workspaceClaim}. */
        private String workspaceClaim;

        /**
         * This issuer is the control plane's: its service tokens ({@code dvara_principal: service}, for an enrolled
         * Agent runtime) are accepted as the CALLER on {@code /v1}, {@code /mcp} and {@code /a2a}, in the workspace
         * the token names, with its {@code scope}. Off: only its users' tokens are read.
         */
        private boolean serviceTokens;

        /**
         * Clients of this identity provider whose client-credentials tokens are accepted as the CALLER, each
         * bound to one workspace. Empty: none.
         */
        private List<ServiceClient> serviceClients = new ArrayList<>();
    }

    /**
     * One identity-provider client that calls the gateway with its own client-credentials token.
     *
     * <p>A token is this client's when its {@code client_id} (or Keycloak's {@code clientId}) claim is
     * {@link #clientId}, or its {@code sub} is {@link #clientId} (Okta) or {@link #subject} (Keycloak's service-account
     * user id). {@code azp} alone is not enough: a user's token from the same app carries it too.
     */
    @Getter
    @Setter
    public static class ServiceClient {
        /** The client's id at the identity provider. */
        private String clientId;
        /** The workspace its calls act in. Required. */
        private String workspace;
        /** What it may do, named as API key scopes; empty takes the token's own {@code scope}. */
        private List<String> scopes = new ArrayList<>();
        /** The agent it calls as, for allowed users' {@code agents} lists; blank for none. */
        private String agent;
        /** The {@code sub} its tokens carry, when that is neither the client id nor sent as {@code client_id}. */
        private String subject;
    }

    /** Fails fast on a configuration that would accept the wrong tokens or none at all. */
    public void validate() {
        validate(false);
    }

    /**
     * {@link #validate()}, allowing no issuer here when {@code issuersArriveLater}: on a gateway that reads identity
     * providers from the control plane's config bundle, the issuers can all come from there.
     */
    public void validate(boolean issuersArriveLater) {
        if (!enabled) {
            return;
        }
        if (resource == null || resource.isBlank()) {
            throw new IllegalStateException("dvara.mcp-gateway.oauth.resource is required when "
                    + "dvara.mcp-gateway.oauth.enabled=true: it is the audience every token must name");
        }
        URI uri;
        try {
            uri = URI.create(resource.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("dvara.mcp-gateway.oauth.resource is not a URI: " + resource);
        }
        if (!uri.isAbsolute() || uri.getHost() == null || uri.getFragment() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || isLoopbackHttp(uri))) {
            throw new IllegalStateException("dvara.mcp-gateway.oauth.resource must be an absolute https URI "
                    + "without a fragment (http is allowed only for localhost): " + resource);
        }
        if ((authorizationServers == null || authorizationServers.isEmpty()) && !issuersArriveLater) {
            throw new IllegalStateException("dvara.mcp-gateway.oauth.authorization-servers needs at least one "
                    + "issuer when dvara.mcp-gateway.oauth.enabled=true");
        }
        List<String> seen = new ArrayList<>();
        for (AuthorizationServer as : authorizationServers) {
            if (as.getIssuer() == null || as.getIssuer().isBlank()) {
                throw new IllegalStateException("dvara.mcp-gateway.oauth.authorization-servers[].issuer is required");
            }
            URI issuer;
            try {
                issuer = URI.create(as.getIssuer());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Authorization server issuer is not a URI: " + as.getIssuer());
            }
            // RFC 8414 §2: an issuer is an https URL with no query or fragment.
            if (!issuer.isAbsolute() || issuer.getHost() == null || issuer.getQuery() != null
                    || issuer.getFragment() != null
                    || !("https".equalsIgnoreCase(issuer.getScheme()) || isLoopbackHttp(issuer))) {
                throw new IllegalStateException("Authorization server issuer must be an https URL with no query "
                        + "or fragment (http is allowed only for localhost): " + as.getIssuer());
            }
            if (seen.contains(as.getIssuer())) {
                throw new IllegalStateException("Authorization server issuer listed twice: " + as.getIssuer());
            }
            seen.add(as.getIssuer());
        }
        for (String entry : clients.getAllowed()) {
            if (entry == null || entry.isBlank()) {
                throw new IllegalStateException("dvara.mcp-gateway.oauth.clients.allowed has a blank entry");
            }
            if (entry.endsWith("/") && !McpClientIdentity.isMetadataDocumentUrl(entry + "x")) {
                throw new IllegalStateException("dvara.mcp-gateway.oauth.clients.allowed entry " + entry
                        + " ends in / but is not an https URL; a prefix entry allows metadata documents under it");
            }
        }
    }

    private static boolean isLoopbackHttp(URI uri) {
        return "http".equalsIgnoreCase(uri.getScheme())
                && ("localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
    }
}
