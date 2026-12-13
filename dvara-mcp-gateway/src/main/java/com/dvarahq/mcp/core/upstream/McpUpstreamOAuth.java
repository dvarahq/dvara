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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpUpstreamAuthRules;
import com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The credential of an MCP server whose upstream auth obtains it with OAuth 2.0 client credentials, for a tool
 * call and for the tool sync alike; and of a DELEGATED server that exchanges the caller's token (RFC 8693),
 * for a tool call only: a sync has no caller.
 *
 * <p>The client secret is resolved like the server's own credential reference: only a credential the server's
 * workspace owns. Any failure refuses the call or fails the sync; there is no stored credential to fall back to, and
 * the caller's own token is never sent in its place.
 */
public final class McpUpstreamOAuth {

    /** The error code of a call refused because no token could be obtained. */
    public static final String FAILED_CODE = "MCP_UPSTREAM_OAUTH_FAILED";

    /** The credential source records name when the credential is an OAuth token. */
    public static final String CREDENTIAL_SOURCE = "oauth_client_credentials";

    /** The credential source records name when the access came from the control plane for a connected server. */
    public static final String AUTHORIZATION_CODE_SOURCE = "oauth_authorization_code";

    /** What records name as this server's credential source. */
    public static String credentialSource(McpServer server) {
        return server.getUpstreamAuth() != null && server.getUpstreamAuth().getOauth() != null
                && server.getUpstreamAuth().getOauth().isAuthorizationCode() ? AUTHORIZATION_CODE_SOURCE
                : CREDENTIAL_SOURCE;
    }

    private McpUpstreamOAuth() {
    }

    /** The outcome of {@link #obtain}. */
    public sealed interface Outcome permits Obtained, Exchanged, Refused {
    }

    /** A token to send where the server's placement puts it. */
    public record Obtained(String token, boolean cached) implements Outcome {
        @Override
        public String toString() {
            return "Obtained[cached=" + cached + "]";   // never the token
        }
    }

    /**
     * No token; the call is refused (502: only an administrator or the authorization server can fix it).
     *
     * @param reason a short, stable reason for the audit record, starting {@code oauth_}
     */
    public record Refused(String reason, String message) implements Outcome {
    }

    /** The error code of a call whose caller token the authorization server refused (403). */
    public static final String EXCHANGE_DENIED_CODE = "MCP_TOKEN_EXCHANGE_DENIED";

    /** The credential source records name when the credential is an exchanged token. */
    public static final String EXCHANGE_SOURCE = "oauth_token_exchange";

    /**
     * Whether this server's own credential comes from a token endpoint (client credentials). A DELEGATED server never:
     * its credential is the caller's, exchanged or passed through.
     */
    public static boolean applies(McpServer server) {
        return server.getUpstreamAuth() != null && server.getUpstreamAuth().hasOAuth()
                && server.getAuthMode() != com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED;
    }

    /** Whether this DELEGATED server exchanges the caller's token. */
    public static boolean exchanges(McpServer server) {
        return server.getAuthMode() == com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED
                && server.getUpstreamAuth() != null && server.getUpstreamAuth().hasTokenExchange();
    }

    /**
     * A token exchanged for the caller's.
     *
     * @param audit what the call is recorded as; never a token
     */
    public record Exchanged(String token, com.dvarahq.gateway.core.oauth.TokenExchangeAudit audit)
            implements Outcome {
        @Override
        public String toString() {
            return "Exchanged[audit=" + audit + "]";   // never the token
        }
    }

    /**
     * Exchanges the caller's token at the server's token endpoint. A refusal's reason starts {@code exchange_};
     * {@code exchange_invalid_grant} means the authorization server refused the caller's token (403), any other an
     * administrator must fix (502). Nothing is sent in its place.
     *
     * @param subjectToken the caller's token: the delegated header, or the caller's own verified OAuth token
     * @param callerKey    the caller's API key id or OAuth client, part of the cache key
     */
    public static Outcome exchange(McpServer server, UpstreamOAuthTokenClient client,
                                   Function<String, Optional<String>> secrets, String subjectToken, String callerKey) {
        var auth = server.getUpstreamAuth();
        List<String> problems = McpUpstreamAuthRules.problems(auth, server.getAuthMode(), true);
        if (!problems.isEmpty()) {
            return new Refused("exchange_invalid_settings", "The token exchange settings of MCP server '"
                    + server.getServerId() + "' are not valid: " + String.join(" ", problems));
        }
        if (client == null) {
            return new Refused("exchange_unavailable", "MCP server '" + server.getServerId()
                    + "' exchanges the caller's token, and this gateway cannot obtain tokens");
        }
        String secret;
        try {
            secret = secrets.apply(auth.getOauth().getClientSecretRef().trim()).orElse(null);
        } catch (RuntimeException e) {
            secret = null;
        }
        if (secret == null || secret.isBlank()) {
            return new Refused("exchange_client_secret_unresolved", "The OAuth client secret of MCP server '"
                    + server.getServerId() + "' could not be resolved");
        }
        var outcome = client.exchange(owner(server), auth.getOauth(), secret, subjectToken, callerKey);
        if (outcome instanceof UpstreamOAuthTokenClient.Exchanged ex) {
            return new Exchanged(ex.accessToken(), ex.audit());
        }
        var failure = (UpstreamOAuthTokenClient.Failure) outcome;
        return new Refused("exchange_" + failure.reason(), "No exchanged token for MCP server '"
                + server.getServerId() + "': " + failure.message());
    }

    /**
     * Obtains the token, from the pod's memory or the token endpoint.
     *
     * @param client  null when the process has no token client, which refuses
     * @param secrets resolves the client secret's credential reference for the server's workspace
     */
    public static Outcome obtain(McpServer server, UpstreamOAuthTokenClient client,
                                 Function<String, Optional<String>> secrets) {
        var auth = server.getUpstreamAuth();
        List<String> problems = McpUpstreamAuthRules.problems(auth, server.getAuthMode(), true,
                client != null && client.authorizationCodeAvailable());
        if (!problems.isEmpty()) {
            return new Refused("oauth_invalid_settings", "The OAuth settings of MCP server '" + server.getServerId()
                    + "' are not valid: " + String.join(" ", problems));
        }
        if (client == null) {
            return new Refused("oauth_unavailable", "MCP server '" + server.getServerId()
                    + "' uses OAuth, and this gateway cannot obtain tokens");
        }
        if (auth.getOauth().isAuthorizationCode()) {
            // The control plane holds and renews the grant; this asks it for the access. No client secret is needed
            // here, and nothing is sent in place of the access when there is none.
            var outcome = client.authorizationCode(owner(server), server.getWorkspaceId(), auth.getOauth());
            if (outcome instanceof UpstreamOAuthTokenClient.Token token) {
                return new Obtained(token.accessToken(), token.cached());
            }
            var failure = (UpstreamOAuthTokenClient.Failure) outcome;
            return new Refused("oauth_" + failure.reason(), "No access for MCP server '" + server.getServerId()
                    + "': " + failure.message());
        }
        String secret;
        try {
            secret = secrets.apply(auth.getOauth().getClientSecretRef().trim()).orElse(null);
        } catch (RuntimeException e) {
            secret = null;
        }
        if (secret == null || secret.isBlank()) {
            return new Refused("oauth_client_secret_unresolved", "The OAuth client secret of MCP server '"
                    + server.getServerId() + "' could not be resolved");
        }
        var outcome = client.token(owner(server), auth.getOauth(), secret);
        if (outcome instanceof UpstreamOAuthTokenClient.Token token) {
            return new Obtained(token.accessToken(), token.cached());
        }
        if (!(outcome instanceof UpstreamOAuthTokenClient.Failure)) {
            return new Refused("oauth_invalid_settings", "MCP server '" + server.getServerId()
                    + "' has no client credentials setting");
        }
        var failure = (UpstreamOAuthTokenClient.Failure) outcome;
        return new Refused("oauth_" + failure.reason(), "No OAuth token for MCP server '" + server.getServerId()
                + "': " + failure.message());
    }

    /** The token client's owner key: the workspace and the server's record, so no two servers share a token. */
    static String owner(McpServer server) {
        return "mcp\u0000" + (server.getWorkspaceId() == null ? "" : server.getWorkspaceId()) + "\u0000"
                + (server.getId() != null ? server.getId() : server.getServerId());
    }
}
