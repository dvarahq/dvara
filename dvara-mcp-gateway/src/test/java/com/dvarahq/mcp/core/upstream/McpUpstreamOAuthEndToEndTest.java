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
import com.dvarahq.gateway.core.mcp.McpCredentialPlacement;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.mcp.McpUpstreamAuth;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.gateway.core.oauth.StubTokenEndpoint;
import com.dvarahq.gateway.core.oauth.UpstreamOAuth;
import com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient;
import com.dvarahq.mcp.core.filter.McpRegistryFilter;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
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
 * An MCP server whose credential is an OAuth 2.0 client credentials token, end to end: the real registry
 * filter and token client against a local token endpoint ({@link StubTokenEndpoint}), and the real native connector
 * against a real MCP server ({@link StatelessStubServer}). The token is fetched, kept, renewed at expiry, and a token
 * that cannot be obtained refuses the call with nothing sent and nothing leaked.
 */
class McpUpstreamOAuthEndToEndTest {

    private final NativeMcpUpstreamConnector connector =
            new NativeMcpUpstreamConnector(null, RegisteredUpstreamEgress.loopbackAllowedForTests());
    private final McpServerCache cache = mock(McpServerCache.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final McpRegistryFilter filter = new McpRegistryFilter(cache, mock(SecretProvider.class),
            ObservationRegistry.NOOP);
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };
    private volatile Instant now = Instant.parse("2026-10-09T12:00:00Z");
    private final UpstreamOAuthTokenClient tokens = new UpstreamOAuthTokenClient(
            RegisteredUpstreamEgress.loopbackAllowedForTests(), Duration.ofSeconds(2), Duration.ofSeconds(5),
            Duration.ofSeconds(30), clock);
    private final StubTokenEndpoint endpoint;
    private StatelessStubServer upstream;

    /** The workspace's credentials, by secret key. */
    private final Map<String, String> secrets = new HashMap<>(Map.of(
            "mcp.client-secret", "client-s3cr3t",
            "mcp.static-token", "static-token"));

    McpUpstreamOAuthEndToEndTest() throws Exception {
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
    void theTokenIsFetchedSentAsBearerAndKeptForTheNextCall() throws Exception {
        McpServer server = server(McpUpstreamAuth.builder().oauth(oauth()).build());

        StatelessStubServer.Received first = callThrough(server);
        StatelessStubServer.Received second = callThrough(server);

        assertThat(first.header("Authorization")).isEqualTo("Bearer token-1");
        assertThat(second.header("Authorization")).isEqualTo("Bearer token-1");
        assertThat(endpoint.requests()).isEqualTo(1);
        assertThat(endpoint.last().form()).containsEntry("grant_type", "client_credentials")
                .containsEntry("scope", "tools.call");
    }

    @Test
    void theTokenGoesWhereThePlacementSays() throws Exception {
        McpServer server = server(McpUpstreamAuth.builder().placement(McpCredentialPlacement.HEADER)
                .headerName("X-API-Key").oauth(oauth()).build());

        StatelessStubServer.Received call = callThrough(server);

        assertThat(call.header("X-API-Key")).isEqualTo("token-1");
        assertThat(call.header("Authorization")).isNull();
    }

    @Test
    void anExpiredTokenIsRenewedAndTheNewOneIsRecordedByFingerprintOnly() throws Exception {
        McpServer server = server(McpUpstreamAuth.builder().oauth(oauth()).build());
        callThrough(server);
        now = now.plus(Duration.ofHours(1));

        StatelessStubServer.Received renewed = callThrough(server);

        assertThat(renewed.header("Authorization")).isEqualTo("Bearer token-2");
        assertThat(endpoint.requests()).isEqualTo(2);
        List<AuditEvent> inUse = events("MCP_CREDENTIAL_IN_USE");
        assertThat(inUse).hasSize(2);
        assertThat(inUse.get(1).payload()).containsEntry("credential_source", "oauth_client_credentials")
                .containsEntry("client_secret_ref", "mcp.client-secret")
                .containsEntry("reason", "token_renewed")
                .containsEntry("previous_fingerprint", inUse.get(0).payload().get("new_fingerprint"));
        assertThat(inUse.get(1).payload().get("new_fingerprint")).isNotNull()
                .isNotEqualTo(inUse.get(1).payload().get("previous_fingerprint"));
        assertNothingLeaked();
    }

    @Test
    void aTokenEndpointThatRefusesRefusesTheCallAndNothingReachesTheServer() throws Exception {
        endpoint.status = 401;
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server(McpUpstreamAuth.builder().oauth(oauth()).build())));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(response.getErrorMessage()).contains("401").contains("invalid_client")
                .doesNotContain("client-s3cr3t");
        assertThat(upstream.received).isEmpty();
        assertThat(events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT).getFirst().payload())
                .containsEntry("reason", "oauth_token_endpoint_status")
                .containsEntry("credential_source", "oauth_client_credentials");
        assertNothingLeaked();
    }

    @Test
    void aRenewalThatFailsRefusesTheCallEvenWhileAnOldTokenWasKept() throws Exception {
        McpServer server = server(McpUpstreamAuth.builder().oauth(oauth()).build());
        callThrough(server);
        now = now.plus(Duration.ofHours(1));
        endpoint.status = 500;
        int before = upstream.received.size();

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(upstream.received).hasSize(before);
    }

    @Test
    void aStoredCredentialIsNeverSentWhenOAuthFails() throws Exception {
        endpoint.status = 503;
        McpServer server = server(McpUpstreamAuth.builder().oauth(oauth()).build());
        server.setCredentialRef("mcp.static-token");   // a row saved before the rule, or a hand-edited bundle
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        server.setUrl(upstream.url());
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(upstream.received).isEmpty();
    }

    @Test
    void anAuthorizationCodeServerIsRefusedWithNothingAskedOrSentEvenWithAStoredGrant() throws Exception {
        // The consent half exists; a gateway cannot renew from a stored grant yet, so it fails closed.
        secrets.put("mcp.vendor.grant", "stored-grant");
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        McpServer server = server(McpUpstreamAuth.builder().oauth(oauth().toBuilder()
                .grant(UpstreamOAuth.AUTHORIZATION_CODE).authorizationUrl("https://as.example.com/authorize")
                .refreshTokenRef("mcp.vendor.grant").build()).build());
        server.setCredentialRef("mcp.static-token");   // never sent in its place
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(response.getErrorMessage()).contains("authorization code grant cannot be used yet")
                .doesNotContain("stored-grant").doesNotContain("client-s3cr3t");
        assertThat(endpoint.requests()).isZero();
        assertThat(upstream.received).isEmpty();
        assertThat(events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT).getFirst().payload())
                .containsEntry("reason", "oauth_invalid_settings");
        assertNothingLeaked();
    }

    private McpServer connectedServer() {
        return server(McpUpstreamAuth.builder().oauth(oauth().toBuilder()
                .grant(UpstreamOAuth.AUTHORIZATION_CODE).authorizationUrl("https://as.example.com/authorize")
                .refreshTokenRef("oauth.grant.stub").build()).build());
    }

    @Test
    void withTheChannelAConnectedServerGetsItsAccessFromTheControlPlaneAndSendsItAsBearer() throws Exception {
        // The control plane holds and renews the grant; the gateway asks only for the access.
        java.util.List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        tokens.accessSource((workspace, connection, scopes) -> {
            asked.add(workspace + "/" + connection + "/" + scopes);
            return new com.dvarahq.gateway.core.upstreamaccess.UpstreamAccess.Granted("token-1", now.plusSeconds(600).getEpochSecond(), scopes);
        });
        McpServer server = connectedServer();

        StatelessStubServer.Received first = callThrough(server);
        StatelessStubServer.Received second = callThrough(server);

        assertThat(first.header("Authorization")).isEqualTo("Bearer token-1");
        assertThat(second.header("Authorization")).isEqualTo("Bearer token-1");
        assertThat(asked).containsExactly("ws-1/oauth.grant.stub/[tools.call]");   // kept in memory after the first
        assertThat(endpoint.requests()).isZero();   // the gateway never asks the upstream's token endpoint
        assertThat(events("MCP_CREDENTIAL_IN_USE").getFirst().payload())
                .containsEntry("credential_source", "oauth_authorization_code")
                .containsEntry("connection_ref", "oauth.grant.stub");
        assertNothingLeaked();
    }

    @Test
    void aRevokedGrantRefusesTheCallWithInvalidGrantAndNothingIsSent() throws Exception {
        tokens.accessSource((workspace, connection, scopes) ->
                new com.dvarahq.gateway.core.upstreamaccess.UpstreamAccess.Refused("invalid_grant", "renewal refused"));
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        McpServer server = connectedServer();
        server.setCredentialRef("mcp.static-token");   // never sent in its place
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(response.getErrorMessage()).contains("connect the server or agent again");
        assertThat(upstream.received).isEmpty();
        assertThat(events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT).getFirst().payload())
                .containsEntry("reason", "oauth_invalid_grant")
                .containsEntry("credential_source", "oauth_authorization_code");
    }

    @Test
    void anUnresolvedClientSecretIsRefusedWithoutAskingForAToken() throws Exception {
        secrets.remove("mcp.client-secret");
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server(McpUpstreamAuth.builder().oauth(oauth()).build())));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(endpoint.requests()).isZero();
        assertThat(events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT).getFirst().payload())
                .containsEntry("reason", "oauth_client_secret_unresolved");
    }

    @Test
    void aGatewayWithNoTokenClientRefusesTheServer() throws Exception {
        filter.setTokenClient(null);
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server(McpUpstreamAuth.builder().oauth(oauth()).build())));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamOAuth.FAILED_CODE);
        assertThat(events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT).getFirst().payload())
                .containsEntry("reason", "oauth_unavailable");
        assertThat(upstream.received).isEmpty();
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    private StatelessStubServer.Received callThrough(McpServer server) throws Exception {
        if (upstream == null) {
            upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        }
        server.setUrl(upstream.url());
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        return upstream.last("tools/call");
    }

    /** No token and no client secret in any audit record. */
    private void assertNothingLeaked() {
        ArgumentCaptor<AuditEvent> all = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(all.capture());
        for (AuditEvent e : all.getAllValues()) {
            assertThat(String.valueOf(e.payload())).doesNotContain("token-1").doesNotContain("token-2")
                    .doesNotContain("client-s3cr3t");
        }
    }

    private List<AuditEvent> events(String type) {
        ArgumentCaptor<AuditEvent> all = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(all.capture());
        return all.getAllValues().stream().filter(e -> type.equals(e.eventType())).toList();
    }

    private UpstreamOAuth oauth() {
        return UpstreamOAuth.builder().tokenUrl(endpoint.url()).clientId("dvara-gw")
                .clientSecretRef("mcp.client-secret").scopes(List.of("tools.call")).build();
    }

    private McpServer server(McpUpstreamAuth auth) {
        return McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).url(upstream != null ? upstream.url() : null)
                .endpointPath("/mcp").status(McpServerStatus.ACTIVE).authMode(McpAuthMode.STORED)
                .upstreamAuth(auth)
                .toolCatalog(List.of(McpToolDefinition.builder().name("echo").build())).build();
    }

    private static McpRequest caller() {
        return McpRequest.builder().workspaceId("ws-1").serverId("stub").operation("tools/call").toolName("echo")
                .body(new java.util.LinkedHashMap<>(Map.of("name", "echo", "arguments", Map.of())))
                .userId("key-name").apiKeyId("key-1").traceId("t-1").build();
    }
}
