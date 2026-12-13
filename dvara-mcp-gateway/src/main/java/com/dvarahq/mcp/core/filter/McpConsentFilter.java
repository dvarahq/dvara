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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrant;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrantRepository;
import com.dvarahq.gateway.core.mcp.signin.McpIdentityProvider;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettings;
import com.dvarahq.mcp.core.auth.McpAuthRefusals;
import com.dvarahq.mcp.core.auth.McpCaller;
import com.dvarahq.mcp.core.auth.McpManagedIdentityProviders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Asks for the user's consent before an OAuth client uses an MCP server or tool for them.
 *
 * <p>Only a token from an identity provider set in the control plane with consent on is checked. An API key, a token from an
 * issuer the environment names, and a token from a provider without consent pass untouched. Runs after the registry
 * filter, so the server exists and a tool call names a tool the server has.</p>
 *
 * <p>A call is allowed when the user's grant for this client, in the token's workspace, covers it: a tool call needs
 * the tool (or all the server's tools), any other use of a server needs the server. Otherwise the call is refused
 * {@value #CONSENT_REQUIRED} with the address of the consent page, where the user signs in and allows or denies. The
 * native {@code /mcp} answers that as MCP's URL elicitation error ({@code -32042}), so a client that supports it opens
 * the page for the user. A grant arrives on the next config bundle; until then the same answer repeats.</p>
 */
public class McpConsentFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpConsentFilter.class);

    /** The refusal when the user has not allowed this client this server or tool. */
    public static final String CONSENT_REQUIRED = "MCP_CONSENT_REQUIRED";

    /** The refusal when consent cannot be asked for: the token names no user or no client, or no page is set. */
    public static final String CONSENT_UNAVAILABLE = "MCP_CONSENT_UNAVAILABLE";

    /** The body field that carries the consent page address. */
    public static final String CONSENT_URL = "consent_url";

    /** The body field that carries the id of this request for consent, for MCP's URL elicitation. */
    public static final String ELICITATION_ID = "elicitation_id";

    private final McpManagedIdentityProviders providers;
    private final McpConsentGrantRepository grants;
    private final McpAuthRefusals refusals;

    public McpConsentFilter(McpManagedIdentityProviders providers, McpConsentGrantRepository grants,
                            com.dvarahq.core.audit.AuditWriter auditWriter) {
        this.providers = providers;
        this.grants = grants;
        this.refusals = new McpAuthRefusals(auditWriter);
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        if (!McpCaller.Method.OAUTH.value().equals(request.getAuthMethod()) || request.getServerId() == null) {
            return chain.doFilter(request);
        }
        Optional<McpIdentityProvider> found = providers.provider(request.getAuthIssuer());
        if (found.isEmpty() || !found.get().consentRequired()) {
            return chain.doFilter(request);
        }
        McpIdentityProvider provider = found.get();
        String tool = "tools/call".equals(request.getOperation()) ? request.getToolName() : null;
        Map<String, String> claims = request.getCallerClaims() == null ? Map.of() : request.getCallerClaims();
        String user = provider.userClaim() == null ? null : claims.get(provider.userClaim());
        String client = request.getClientId();
        if (user == null || user.isBlank()) {
            return refuse(request, provider, null, client, tool, CONSENT_UNAVAILABLE,
                    "This identity provider asks for consent, and the token has no " + provider.userClaim()
                            + " claim to name the user by.", null);
        }
        if (client == null || client.isBlank()) {
            return refuse(request, provider, user, null, tool, CONSENT_UNAVAILABLE,
                    "This identity provider asks for consent, and the token names no client.", null);
        }
        Optional<McpConsentGrant> grant = grants.find(request.getWorkspaceId(), provider.issuer(), user, client);
        if (grant.isPresent() && grant.get().covers(request.getServerId(), tool)) {
            return chain.doFilter(request);
        }
        McpSignInSettings settings = providers.settings();
        String link = settings.consentLink(provider, client, request.getWorkspaceId(), request.getServerId(), tool);
        if (link == null) {
            return refuse(request, provider, user, client, tool, CONSENT_UNAVAILABLE,
                    "This identity provider asks for consent, and no consent page is set in the control plane.", null);
        }
        String what = tool != null ? "the tool " + tool + " on " + request.getServerId() : request.getServerId();
        return refuse(request, provider, user, client, tool, CONSENT_REQUIRED,
                "Allow this client to use " + what + " for you first: open the consent page.", link);
    }

    private McpResponse refuse(McpRequest request, McpIdentityProvider provider, String user, String client,
                               String tool, String code, String message, String link) {
        log.info("MCP call needs consent: {} provider={} client={} server={} tool={} trace_id={}", code,
                provider.id(), client, request.getServerId(), tool, request.getTraceId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reason", code);
        payload.put("auth_method", McpCaller.Method.OAUTH.value());
        payload.put("auth_issuer", provider.issuer());
        payload.put("provider_id", provider.id());
        if (user != null) {
            payload.put("user_id", user);
        }
        if (client != null) {
            payload.put("client_id", client);
        }
        payload.put("server_id", request.getServerId());
        payload.put("operation", request.getOperation());
        if (tool != null) {
            payload.put("tool", tool);
        }
        if (request.getTraceId() != null) {
            payload.put("trace_id", request.getTraceId());
        }
        refusals.record(request.getWorkspaceId(), provider.issuer() + "|" + user + "|" + client, payload);

        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", "mcp_consent");
        error.put("code", code.toLowerCase(java.util.Locale.ROOT));
        if (link != null) {
            error.put(CONSENT_URL, link);
            error.put(ELICITATION_ID, java.util.UUID.randomUUID().toString());
        }
        return McpResponse.builder()
                .httpStatus(403)
                .errorCode(code)
                .errorMessage(message)
                .body(Map.of("error", error))
                .build();
    }

    @Override
    public int order() {
        return 405;   // after the registry (400): the server exists and the tool is the server's own
    }
}
