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

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.gateway.core.apikey.ApiKeyValidity;
import com.dvarahq.gateway.core.apikey.PlaneApiKeyScope;

import java.net.URI;
import java.util.List;
import java.util.Optional;

/**
 * The one place the MCP plane decides who a bearer credential belongs to. Both the native
 * endpoint's guard ({@code NativeMcpEndpointFilter}) and the governance chain's {@code McpAuthFilter}
 * call it, so the two cannot disagree about what is accepted.
 *
 * <p>A bearer shaped like a JWT is an OAuth access token when OAuth is enabled, and is checked by
 * {@link McpAccessTokenValidator}. Anything else is a DVARA API key, looked up by hash as before —
 * unless {@code dvara.mcp-gateway.oauth.api-keys-enabled=false}. With OAuth disabled nothing changes:
 * every bearer is an API key.</p>
 *
 * <p>It also builds the {@code WWW-Authenticate} challenge (RFC 6750 §3, RFC 9728 §5.1) that tells an
 * OAuth client where this resource's metadata is. The challenge is only sent with OAuth enabled: a
 * gateway that accepts no tokens has no metadata to point at.</p>
 */
public class McpCallerAuthenticator {

    /** Where RFC 9728 puts protected-resource metadata. */
    public static final String WELL_KNOWN_PREFIX = "/.well-known/oauth-protected-resource";

    private final ApiKeyRepository apiKeyRepository;
    private final McpOAuthProperties oauth;
    private final McpAccessTokenValidator tokenValidator;
    private final McpClientPolicy clientPolicy;

    /**
     * Where a refused OAuth client is recorded, as {@code MCP_CLIENT_REFUSED}; and a revoked API key,
     * as {@code API_KEY_REVOKED_BLOCK}. Null records nothing.
     */
    private com.dvarahq.core.audit.AuditWriter auditWriter;

    public void setAuditWriter(com.dvarahq.core.audit.AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
        this.refusals = new McpAuthRefusals(auditWriter);
    }

    /** Where a scope refusal and a refused credential type are recorded, one event per caller per minute. */
    private McpAuthRefusals refusals = new McpAuthRefusals(null);

    /** API keys only. */
    public McpCallerAuthenticator(ApiKeyRepository apiKeyRepository) {
        this(apiKeyRepository, null, null);
    }

    public McpCallerAuthenticator(ApiKeyRepository apiKeyRepository, McpOAuthProperties oauth,
                                  McpAccessTokenValidator tokenValidator) {
        this.apiKeyRepository = apiKeyRepository;
        this.oauth = oauth;
        this.tokenValidator = tokenValidator;
        this.clientPolicy = new McpClientPolicy(oauth != null ? oauth.getClients() : null);
    }

    public boolean oauthEnabled() {
        return oauth != null && oauth.isEnabled() && tokenValidator != null;
    }

    public Optional<McpOAuthProperties> oauthProperties() {
        return oauthEnabled() ? Optional.of(oauth) : Optional.empty();
    }

    /**
     * The issuers tokens are accepted from now: the environment's, then those set in the control plane. Empty with
     * OAuth off.
     */
    public List<String> authorizationServers() {
        return oauthEnabled() ? tokenValidator.issuers() : List.of();
    }

    public McpAuthOutcome authenticate(String bearer) {
        return authenticate(bearer, null);
    }

    /** {@link #authenticate(String)}, with the request's trace id for the record of a refused credential. */
    /** The service-token check; null accepts none. */
    private com.dvarahq.gateway.core.auth.ServiceTokenVerifier serviceTokens;
    /** The delegated user's check, so listing, calls and audit read the same user; null reads none. */
    private com.dvarahq.gateway.core.auth.UserTokenVerifier userTokens;

    public void setServiceTokens(com.dvarahq.gateway.core.auth.ServiceTokenVerifier serviceTokens) {
        this.serviceTokens = serviceTokens;
    }

    public void setUserTokens(com.dvarahq.gateway.core.auth.UserTokenVerifier userTokens) {
        this.userTokens = userTokens;
    }

    /**
     * {@code caller} acting for the user its delegated token names, when that token verifies and fits the
     * caller's workspace; else {@code caller} unchanged. An OAuth caller is a user already: unchanged. The one place the
     * delegated user is read, for tools/list, tools/call and the audit alike.
     */
    public McpCaller withDelegatedUser(McpCaller caller, String delegatedToken) {
        if (caller == null || caller.method() == McpCaller.Method.OAUTH || userTokens == null
                || delegatedToken == null || delegatedToken.isBlank()) {
            return caller;
        }
        var user = userTokens.verify(delegatedToken.trim()).orElse(null);
        return user != null && user.fitsWorkspace(caller.workspaceId()) ? caller.withDelegatedUser(user) : caller;
    }

    public McpAuthOutcome authenticate(String bearer, String traceId) {
        if (bearer == null || bearer.isBlank()) {
            return new McpAuthOutcome.Refused(401, "MCP_AUTH_REQUIRED", "Bearer token required", null, null);
        }
        // A service token (the control plane's for an agent runtime, or an identity provider's client) is the
        // caller, whether or not MCP OAuth is on. Any other token goes on to the checks below.
        if (serviceTokens != null && McpAccessTokenValidator.looksLikeJwt(bearer)) {
            var outcome = serviceTokens.check(bearer);
            if (outcome instanceof com.dvarahq.gateway.core.auth.ServiceTokenVerifier.Refused refused) {
                return new McpAuthOutcome.Refused(401, "MCP_TOKEN_INVALID", refused.reason(),
                        oauthEnabled() ? "invalid_token" : null, null);
            }
            if (outcome instanceof com.dvarahq.gateway.core.auth.ServiceTokenVerifier.Service service) {
                var s = service.caller();
                return new McpAuthOutcome.Authenticated(new McpCaller(McpCaller.Method.SERVICE, s.workspaceId(),
                        s.principal(), null, s.scopes(), s.issuer(), s.subject(), null, null, List.of(),
                        s.agentId(), null, s.controlPlaneIssued()));
            }
        }
        if (oauthEnabled() && McpAccessTokenValidator.looksLikeJwt(bearer)) {
            try {
                McpAccessTokenValidator.ValidatedToken token = tokenValidator.validate(bearer);
                // The token is good; is the client it was issued to one this gateway accepts?
                McpClientPolicy.Decision decision = clientPolicy.evaluate(token.clientId());
                if (decision instanceof McpClientPolicy.Refused refused) {
                    recordClientRefusal(token, refused);
                    return new McpAuthOutcome.Refused(403, refused.code(), refused.message(), null, null);
                }
                McpClientIdentity client = ((McpClientPolicy.Accepted) decision).client();
                return new McpAuthOutcome.Authenticated(new McpCaller(McpCaller.Method.OAUTH, token.workspaceId(),
                        token.subject(), null, token.scopes(), token.issuer(), token.subject(), client,
                        McpCaller.templatableClaims(token.claims()),
                        McpCaller.groups(token.claims(), oauth.getGroupsClaim())));
            } catch (McpAccessTokenValidator.InvalidTokenException e) {
                return new McpAuthOutcome.Refused(401, "MCP_TOKEN_INVALID", e.getMessage(), "invalid_token", null);
            }
        }
        if (oauthEnabled() && !oauth.isApiKeysEnabled()) {
            recordDisabledApiKey(bearer, traceId);
            return new McpAuthOutcome.Refused(401, "MCP_TOKEN_INVALID",
                    "This gateway accepts OAuth access tokens only", "invalid_token", null);
        }
        Optional<ApiKey> found = apiKeyRepository.findByKeyHash(ApiKeyGenerator.hash(bearer));
        if (found.isEmpty()) {
            return new McpAuthOutcome.Refused(401, "MCP_AUTH_INVALID", "Invalid API key",
                    oauthEnabled() ? "invalid_token" : null, null);
        }
        ApiKey key = found.get();
        // The rule /v1 uses, from one place, so the planes cannot drift apart again.
        switch (ApiKeyValidity.of(key)) {
            case REVOKED -> {
                // Recorded, as /v1 records it. A key revoked on the revocation list reads as revoked here too.
                com.dvarahq.gateway.core.apikey.RevokedKeyRefusal.record(auditWriter, "mcp", "MCP_AUTH_REVOKED", key);
                return new McpAuthOutcome.Refused(401, "MCP_AUTH_REVOKED", "API key has been revoked",
                        oauthEnabled() ? "invalid_token" : null, null);
            }
            case EXPIRED -> {
                com.dvarahq.gateway.core.apikey.ExpiredKeyRefusal.record(auditWriter, "mcp", "MCP_AUTH_EXPIRED", key);
                return new McpAuthOutcome.Refused(401, "MCP_AUTH_EXPIRED", "API key has expired",
                        oauthEnabled() ? "invalid_token" : null, null);
            }
            case VALID -> { }
        }
        return new McpAuthOutcome.Authenticated(new McpCaller(McpCaller.Method.API_KEY, key.getWorkspaceId(),
                key.getName(), key.getId(), key.getScopes(), null, null));
    }

    /**
     * Whether {@code caller} may perform {@code operation}. An API key with no scopes is unrestricted, as
     * before. A token is held to its scopes when {@code enforce-scopes} is on (the default): a token with
     * none may do nothing a scope governs.
     */
    public Optional<McpAuthOutcome.Refused> authorize(McpCaller caller, String operation) {
        Optional<PlaneApiKeyScope> needed = PlaneApiKeyScope.forMcpOperation(operation);
        if (needed.isEmpty()) {
            return Optional.empty();
        }
        List<String> scopes = caller.scopes();
        boolean permitted;
        if (caller.method() == McpCaller.Method.SERVICE) {
            // A service token is held to its scopes, the narrow mcp:call:<server>/<tool> counting for mcp:call
            permitted = com.dvarahq.gateway.core.auth.NarrowScopes.holds(scopes, needed.get().value());
        } else if (caller.method() == McpCaller.Method.OAUTH && oauth != null && oauth.isEnforceScopes()) {
            permitted = com.dvarahq.gateway.core.auth.NarrowScopes.holds(scopes, needed.get().value());
        } else {
            permitted = PlaneApiKeyScope.permits(scopes, needed);
        }
        if (permitted) {
            return Optional.empty();
        }
        String what = caller.method() == McpCaller.Method.OAUTH ? "This access token's"
                : caller.method() == McpCaller.Method.SERVICE ? "This service token's" : "This API key's";
        return Optional.of(new McpAuthOutcome.Refused(403, "MCP_SCOPE_DENIED",
                what + " scopes do not cover " + operation + "; this operation needs "
                        + needed.get().value() + ".",
                oauthEnabled() ? "insufficient_scope" : null, needed.get().value()));
    }

    /** The code of a tools/call a narrow {@code mcp:call:<server>/<tool>} scope does not name. */
    public static final String TOOL_SCOPE_DENIED = "MCP_SCOPE_DENIED";

    /**
     * The refusal of a tools/call of {@code tool} on {@code serverId} that a credential's narrow
     * {@code mcp:call:<server>/<tool>} scopes leave out (the caller's token, or the delegated user's); empty when
     * allowed.
     */
    public Optional<McpAuthOutcome.Refused> authorizeTool(McpCaller caller, String serverId, String tool) {
        if (caller == null || serverId == null || tool == null || caller.mayCallTool(serverId, tool)) {
            return Optional.empty();
        }
        String needed = com.dvarahq.gateway.core.auth.NarrowScopes.MCP_CALL_PREFIX + serverId + "/" + tool;
        return Optional.of(new McpAuthOutcome.Refused(403, TOOL_SCOPE_DENIED, "This call's token scopes name other "
                + "tools; calling " + serverId + "/" + tool + " needs " + needed + ".",
                oauthEnabled() ? "insufficient_scope" : null, needed));
    }

    /**
     * The {@code WWW-Authenticate} value for a refusal, or empty with OAuth disabled. A missing credential
     * gets the metadata location and the scopes to ask for; a bad one {@code error="invalid_token"}; a
     * scope refusal {@code error="insufficient_scope"} and the one scope needed.
     */
    public Optional<String> challenge(McpAuthOutcome.Refused refused) {
        if (!oauthEnabled()) {
            return Optional.empty();
        }
        StringBuilder value = new StringBuilder("Bearer resource_metadata=\"").append(resourceMetadataUrl()).append('"');
        if (refused.bearerError() != null) {
            value.append(", error=\"").append(refused.bearerError()).append('"');
        }
        String scope = refused.requiredScope();
        if (scope == null && refused.bearerError() == null && refused.status() == 401
                && oauth.getScopesSupported() != null
                && !oauth.getScopesSupported().isEmpty()) {
            scope = String.join(" ", oauth.getScopesSupported());
        }
        if (scope != null) {
            value.append(", scope=\"").append(scope).append('"');
        }
        if (refused.bearerError() != null && refused.message() != null) {
            value.append(", error_description=\"").append(quoteSafe(refused.message())).append('"');
        }
        return Optional.of(value.toString());
    }

    /**
     * The metadata URL for the configured resource: the well-known prefix inserted between the origin and
     * the resource's path (RFC 9728 §3.1), e.g. {@code https://gw.example.com/.well-known/oauth-protected-resource/mcp}.
     */
    public String resourceMetadataUrl() {
        return resourceMetadataUrl(oauth.getResource());
    }

    public static String resourceMetadataUrl(String resource) {
        URI uri = URI.create(resource.trim());
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (path.equals("/")) {
            path = "";
        }
        return uri.getScheme() + "://" + uri.getRawAuthority() + WELL_KNOWN_PREFIX + path;
    }

    /**
     * A scope refusal, as {@code MCP_AUTH_REFUSED} with {@code reason: MCP_SCOPE_DENIED}: the operation, the tool
     * when known, the scope needed and the caller by identifiers. Best effort, and one event per caller per minute.
     *
     * @param surface {@code native} (refused by {@code /mcp} before the handler) or {@code chain} (by the governed chain,
     *                as on the REST path {@code /mcp/{serverId}/...})
     */
    public void recordScopeRefusal(McpCaller caller, String operation, String toolName, String requiredScope,
                                   String surface, String traceId) {
        if (caller == null) {
            return;
        }
        refusals.record(caller.workspaceId(), McpAuthRefusals.callerKey(caller),
                McpAuthRefusals.scopePayload(caller, operation, toolName, requiredScope, surface, traceId));
    }

    /**
     * A DVARA API key sent while the gateway accepts OAuth tokens only. Looked up by hash only to name it: a
     * key that exists is recorded in its workspace, by its id. An unknown value is not recorded: there is no workspace
     * to put it in, and anyone can send one.
     */
    private void recordDisabledApiKey(String bearer, String traceId) {
        if (auditWriter == null) {
            return;
        }
        try {
            Optional<ApiKey> key = apiKeyRepository.findByKeyHash(ApiKeyGenerator.hash(bearer));
            if (key.isEmpty()) {
                return;
            }
            java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("reason", "MCP_TOKEN_INVALID");
            payload.put("cause", "api_keys_disabled");
            payload.put("auth_method", McpCaller.Method.API_KEY.value());
            payload.put("api_key_id", key.get().getId());
            if (traceId != null) {
                payload.put("trace_id", traceId);
            }
            refusals.record(key.get().getWorkspaceId(), "api_key:" + key.get().getId(), payload);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(McpCallerAuthenticator.class)
                    .warn("Could not record a refused API key: {}", e.toString());
        }
    }

    /** Best-effort: the 403 is the contract, the record is not allowed to break it. The token is never recorded. */
    private void recordClientRefusal(McpAccessTokenValidator.ValidatedToken token, McpClientPolicy.Refused refused) {
        if (auditWriter == null) {
            return;
        }
        try {
            java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("reason", refused.code());
            if (refused.client().clientId() != null) {
                payload.put("client_id", refused.client().clientId());
            }
            payload.put("client_registration", refused.client().registration().value());
            payload.put("auth_issuer", token.issuer());
            payload.put("user_id", token.subject());
            auditWriter.write(new com.dvarahq.core.audit.AuditEvent(com.dvarahq.core.id.Ids.newId(),
                    java.time.Instant.now(), token.workspaceId(), "MCP_CLIENT_REFUSED", payload));
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(McpCallerAuthenticator.class)
                    .warn("Failed to write MCP_CLIENT_REFUSED audit event: {}", e.getMessage());
        }
    }

    /** The audit event of a request refused for a DVARA credential in the delegated header. */
    public static final String TOKEN_PASSTHROUGH_REFUSED_EVENT = "MCP_TOKEN_PASSTHROUGH_REFUSED";

    /**
     * Records a request refused because its delegated header held a DVARA credential. Names the caller's key
     * by id and the reason, never the token. Best effort: the 400 is the contract, the record may not break it.
     *
     * @param reason {@code passthrough} (the caller's own credential) or {@code dvara_credential} (another one)
     */
    public void recordTokenPassthroughRefusal(McpCaller caller, String reason, String operation, String traceId) {
        if (auditWriter == null || caller == null) {
            return;
        }
        try {
            java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("reason", reason);
            payload.put("operation", operation);
            payload.put("api_key_id", caller.apiKeyId());
            payload.put("auth_method", caller.method().value());
            payload.put("error_code", "MCP_TOKEN_PASSTHROUGH");
            payload.put("policy_decision", "DENY");
            payload.put("trace_id", traceId);
            auditWriter.write(new com.dvarahq.core.audit.AuditEvent(com.dvarahq.core.id.Ids.newId(),
                    java.time.Instant.now(), caller.workspaceId(), TOKEN_PASSTHROUGH_REFUSED_EVENT, payload));
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(McpCallerAuthenticator.class)
                    .warn("Failed to write {} audit event: {}", TOKEN_PASSTHROUGH_REFUSED_EVENT, e.getMessage());
        }
    }

    /** RFC 6750 §3: error_description is limited to %x20-21 / %x23-5B / %x5D-7E — no quote, no backslash. */
    private static String quoteSafe(String message) {
        StringBuilder out = new StringBuilder(message.length());
        for (char c : message.toCharArray()) {
            if (c >= 0x20 && c <= 0x7E && c != '"' && c != '\\') {
                out.append(c);
            } else {
                out.append(' ');
            }
        }
        return out.toString();
    }
}
