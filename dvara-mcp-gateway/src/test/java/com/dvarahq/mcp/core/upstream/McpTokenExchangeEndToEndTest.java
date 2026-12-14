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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver;
import com.dvarahq.gateway.core.mcp.McpAuthMode;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolCallRecord;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.mcp.McpUpstreamAuth;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.gateway.core.oauth.StubTokenEndpoint;
import com.dvarahq.gateway.core.oauth.TokenExchangeAudit;
import com.dvarahq.gateway.core.oauth.UpstreamOAuth;
import com.dvarahq.gateway.core.oauth.UpstreamOAuthSubjectSource;
import com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient;
import com.dvarahq.mcp.core.filter.McpAuditPreFilter;
import com.dvarahq.mcp.core.filter.McpRegistryFilter;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A DELEGATED MCP server that exchanges the caller's token (RFC 8693), end to end: the real registry and audit
 * filters and token client against a local token endpoint that checks the RFC 8693 form, and the real native connector
 * against a real MCP server. The upstream sees only the exchanged token; a DELEGATED server passes the caller's own
 * token only by explicit choice; a failed exchange sends nothing; no token appears in a record or an error.
 */
class McpTokenExchangeEndToEndTest {

    private static final String CALLER_TOKEN = "caller-obo-token-MARKER";

    private final NativeMcpUpstreamConnector connector =
            new NativeMcpUpstreamConnector(null, RegisteredUpstreamEgress.loopbackAllowedForTests());
    private final McpServerCache cache = mock(McpServerCache.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final McpRegistryFilter filter = new McpRegistryFilter(cache, mock(SecretProvider.class),
            ObservationRegistry.NOOP);
    private final McpAuditPreFilter auditFilter = new McpAuditPreFilter(audit);
    private final UpstreamOAuthTokenClient tokens = new UpstreamOAuthTokenClient(
            RegisteredUpstreamEgress.loopbackAllowedForTests(), Duration.ofSeconds(2), Duration.ofSeconds(5),
            Duration.ofSeconds(30), java.time.Clock.systemUTC());
    private final StubTokenEndpoint endpoint;
    private StatelessStubServer upstream;
    private McpRequest lastRequest;
    private McpResponse lastResponse;

    private final Map<String, String> secrets = new HashMap<>(Map.of("mcp.client-secret", "client-s3cr3t"));

    McpTokenExchangeEndToEndTest() throws Exception {
        endpoint = new StubTokenEndpoint();
        filter.setOwnedCredentials(new WorkspaceCredentialResolver() {
            @Override
            public Optional<String> resolveOwned(String workspaceId, String secretKey) {
                return Optional.ofNullable(secrets.get(secretKey));
            }

            @Override
            public boolean owns(String workspaceId, String secretKey) {
                return secrets.containsKey(secretKey);
            }
        });
        filter.setAuditWriter(audit);
        filter.setTokenClient(tokens);
    }

    @AfterEach
    void stop() throws Exception {
        connector.evictAll();
        endpoint.close();
        if (upstream != null) {
            upstream.close();
        }
    }

    @Test
    void theCallersTokenIsExchangedAndOnlyTheExchangedTokenReachesTheServer() throws Exception {
        McpServer server = server(exchange(null));

        StatelessStubServer.Received call = callThrough(server, caller(CALLER_TOKEN));

        String issued = endpoint.issuedTokens.getLast();
        assertThat(call.header("Authorization")).isEqualTo("Bearer " + issued);
        assertThat(String.valueOf(call.headers())).doesNotContain(CALLER_TOKEN);
        assertThat(endpoint.last().form())
                .containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                .containsEntry("subject_token", CALLER_TOKEN)
                .containsEntry("subject_token_type", UpstreamOAuth.ACCESS_TOKEN_TYPE)
                .containsEntry("audience", "github-api")
                .containsEntry("resource", "https://api.github.example")
                .containsEntry("scope", "repo.read")
                .doesNotContainKey("actor_token");
        assertThat(endpoint.last().authorization()).startsWith("Basic ");

        Map<String, Object> intent = events("MCP_TOOL_INTENT").getFirst().payload();
        assertThat(intent).containsEntry("auth_mode", "delegated")
                .containsEntry("delegation_mode", "exchange")
                .containsEntry("subject_token_fingerprint", TokenExchangeAudit.fingerprint(CALLER_TOKEN))
                .containsEntry("issued_token_fingerprint", TokenExchangeAudit.fingerprint(issued))
                .containsEntry("actor", "dvara-gw").containsEntry("actor_subject", "dvara-gw")
                .containsEntry("audience", "github-api").containsEntry("resource", "https://api.github.example")
                .containsEntry("issued_token_type", UpstreamOAuth.ACCESS_TOKEN_TYPE)
                .containsEntry("cached", false)
                .doesNotContainKey("subject");   // a header token nobody verified is never named

        McpToolCallRecord row = McpAuditPreFilter.toolCallRecord(lastRequest, lastResponse);
        assertThat(row.getDelegationMode()).isEqualTo("exchange");
        assertThat(row.getIssuedTokenFingerprint()).isEqualTo(TokenExchangeAudit.fingerprint(issued));
        assertThat(row.getExchangeAudience()).isEqualTo("github-api");
        assertThat(row.getExchangeScopes()).containsExactly("repo.read");
        assertNoTokenRecorded(issued);
    }

    @Test
    void eachCallerGetsItsOwnExchangedTokenAndTheSameCallerReusesIts() throws Exception {
        McpServer server = server(exchange(null));

        String a1 = callThrough(server, caller("token-of-alice")).header("Authorization");
        String b = callThrough(server, caller("token-of-bob")).header("Authorization");
        String a2 = callThrough(server, caller("token-of-alice")).header("Authorization");

        assertThat(b).isNotEqualTo(a1);
        assertThat(a2).isEqualTo(a1);
        assertThat(endpoint.requests()).isEqualTo(2);
    }

    @Test
    void theCallersOwnVerifiedOAuthTokenCanBeTheSubjectAndIsThenNamed() throws Exception {
        McpServer server = server(exchange(UpstreamOAuthSubjectSource.CALLER_OAUTH_TOKEN));
        String callerOAuth = StubTokenEndpoint.jwt("{\"sub\":\"alice\",\"aud\":\"dvara\"}");
        McpRequest request = caller(null);
        request.setApiKey(callerOAuth);
        request.setApiKeyId(null);
        request.setAuthMethod("oauth");
        request.setAuthIssuer("https://idp.example");
        request.setUserId("alice");

        StatelessStubServer.Received call = callThrough(server, request);

        assertThat(endpoint.last().form()).containsEntry("subject_token", callerOAuth);
        assertThat(call.header("Authorization")).isEqualTo("Bearer " + endpoint.issuedTokens.getLast())
                .doesNotContain(callerOAuth);
        assertThat(events("MCP_TOOL_INTENT").getFirst().payload()).containsEntry("subject", "alice");

        // an API key caller has no OAuth token to exchange: refused, nothing asked for, nothing sent
        upstream.received.clear();
        int asked = endpoint.requests();
        McpResponse refused = filter.filter(caller(null), r -> connector.forward(r));
        assertThat(refused.getHttpStatus()).isEqualTo(401);
        assertThat(refused.getErrorCode()).isEqualTo("MCP_DELEGATED_TOKEN_REQUIRED");
        assertThat(endpoint.requests()).isEqualTo(asked);
        assertThat(upstream.received).isEmpty();
    }

    @Test
    void aRefusedCallerTokenIs403AndAnyOtherFailureIs502AndNothingIsSent() throws Exception {
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        McpServer server = server(exchange(null));
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server));

        endpoint.status = 400;
        endpoint.error = "invalid_grant";
        McpResponse denied = filter.filter(caller(CALLER_TOKEN), connector::forward);
        assertThat(denied.getHttpStatus()).isEqualTo(403);
        assertThat(denied.getErrorCode()).isEqualTo(McpUpstreamOAuth.EXCHANGE_DENIED_CODE);

        endpoint.error = "invalid_target";
        McpResponse failed = filter.filter(caller(CALLER_TOKEN), connector::forward);
        assertThat(failed.getHttpStatus()).isEqualTo(502);
        assertThat(failed.getErrorCode()).isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(failed.getErrorMessage()).contains("invalid_target").doesNotContain("s3cr3t")
                .doesNotContain(CALLER_TOKEN);
        assertThat(String.valueOf(denied.getBody())).doesNotContain(CALLER_TOKEN);

        assertThat(upstream.received).as("neither the caller's token nor anything else was sent").isEmpty();
        List<AuditEvent> refusals = events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT);
        assertThat(refusals.get(0).payload()).containsEntry("reason", "exchange_invalid_grant")
                .containsEntry("delegation_mode", "exchange")
                .containsEntry("subject_token_fingerprint", TokenExchangeAudit.fingerprint(CALLER_TOKEN));
        assertThat(refusals.get(1).payload()).containsEntry("reason", "exchange_token_endpoint_status");
        assertNoTokenRecorded(null);
    }

    @Test
    void aWiderScopeOrAnIssuedTokenWithNoActorIsRefused() throws Exception {
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server(exchange(null))));

        endpoint.exchangeScope = "repo.read repo.admin";
        assertThat(filter.filter(caller(CALLER_TOKEN), connector::forward).getErrorCode())
                .isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        endpoint.exchangeScope = null;
        endpoint.exchangeFormat = "jwt-no-act";
        assertThat(filter.filter(caller("another"), connector::forward).getErrorCode())
                .isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(upstream.received).isEmpty();
        assertThat(events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT)).extracting(e -> e.payload().get("reason"))
                .containsExactly("exchange_scope_widened", "exchange_act_claim_missing");
    }

    @Test
    void aDelegatedServerPassesTheCallersTokenOnlyByExplicitChoiceAndRecordsIt() throws Exception {
        McpServer neither = server(null);
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        neither.setUrl(upstream.url());
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(neither));

        McpResponse refused = filter.filter(caller(CALLER_TOKEN), connector::forward);
        assertThat(refused.getHttpStatus()).isEqualTo(502);
        assertThat(refused.getErrorCode()).isEqualTo(McpUpstreamAuthHeaders.REFUSED_CODE);
        assertThat(upstream.received).isEmpty();
        assertThat(events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT).getFirst().payload())
                .containsEntry("reason", "delegation_not_chosen");

        McpServer passthrough = server(null);
        passthrough.setDelegatedPassthrough(true);
        StatelessStubServer.Received call = callThrough(passthrough, caller(CALLER_TOKEN));
        assertThat(call.header("Authorization")).isEqualTo("Bearer " + CALLER_TOKEN);
        assertThat(events("MCP_TOOL_INTENT").getFirst().payload()).containsEntry("delegation_mode", "passthrough")
                .containsKey("token_fingerprint");
        assertThat(McpAuditPreFilter.toolCallRecord(lastRequest, lastResponse).getDelegationMode())
                .isEqualTo("passthrough");
        assertThat(endpoint.requests()).isZero();
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    private StatelessStubServer.Received callThrough(McpServer server, McpRequest request) throws Exception {
        if (upstream == null) {
            upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        }
        server.setUrl(upstream.url());
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server));

        McpResponse response = filter.filter(request, r -> auditFilter.filter(r, connector::forward));
        lastRequest = request;
        lastResponse = response;

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        return upstream.last("tools/call");
    }

    /** No caller token, exchanged token or client secret in any audit record. */
    private void assertNoTokenRecorded(String issued) {
        ArgumentCaptor<AuditEvent> all = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(all.capture());
        for (AuditEvent e : all.getAllValues()) {
            String payload = String.valueOf(e.payload());
            assertThat(payload).doesNotContain(CALLER_TOKEN).doesNotContain("client-s3cr3t");
            for (String token : endpoint.issuedTokens) {
                assertThat(payload).doesNotContain(token);
            }
            if (issued != null) {
                assertThat(payload).doesNotContain(issued);
            }
        }
    }

    private List<AuditEvent> events(String type) {
        ArgumentCaptor<AuditEvent> all = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(all.capture());
        return all.getAllValues().stream().filter(e -> type.equals(e.eventType())).toList();
    }

    private UpstreamOAuth exchange(UpstreamOAuthSubjectSource source) {
        return UpstreamOAuth.builder().grant(UpstreamOAuth.TOKEN_EXCHANGE).tokenUrl(endpoint.url())
                .clientId("dvara-gw").clientSecretRef("mcp.client-secret").scopes(List.of("repo.read"))
                .audience("github-api").resource("https://api.github.example").subjectTokenSource(source).build();
    }

    private McpServer server(UpstreamOAuth oauth) {
        return McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).url(upstream != null ? upstream.url() : null)
                .endpointPath("/mcp").status(McpServerStatus.ACTIVE).authMode(McpAuthMode.DELEGATED)
                .upstreamAuth(oauth == null ? null : McpUpstreamAuth.builder().oauth(oauth).build())
                .toolCatalog(List.of(McpToolDefinition.builder().name("echo").build())).build();
    }

    private static McpRequest caller(String delegated) {
        return McpRequest.builder().workspaceId("ws-1").serverId("stub").operation("tools/call").toolName("echo")
                .body(new java.util.LinkedHashMap<>(Map.of("name", "echo", "arguments", Map.of())))
                .apiKey("dvara-key-secret").authMethod("api_key")
                .userId("key-name").apiKeyId("key-1").traceId("t-1").delegatedToken(delegated).build();
    }
}
