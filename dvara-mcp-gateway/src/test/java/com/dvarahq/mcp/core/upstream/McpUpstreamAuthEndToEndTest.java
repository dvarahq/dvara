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
import com.dvarahq.gateway.core.mcp.McpUpstreamHeader;
import com.dvarahq.mcp.core.filter.McpRegistryFilter;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What reaches an MCP server for each credential placement and each kind of extra header. Each test runs the
 * real registry filter, which resolves the credential and the headers, and the real native connector against a real
 * HTTP server ({@link StatelessStubServer}) that keeps every request's headers.
 */
class McpUpstreamAuthEndToEndTest {

    private static final RegisteredUpstreamEgressHolder EGRESS = new RegisteredUpstreamEgressHolder();

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, EGRESS.loopback);
    private final McpServerCache cache = mock(McpServerCache.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final McpRegistryFilter filter = new McpRegistryFilter(cache, mock(SecretProvider.class),
            ObservationRegistry.NOOP);
    private StatelessStubServer upstream;

    /** The workspace's credentials, by secret key. */
    private final Map<String, String> secrets = Map.of(
            "mcp.token", "s3cr3t",
            "mcp.basic", "alice:pa55",
            "mcp.tenant-key", "tenant-secret");

    McpUpstreamAuthEndToEndTest() {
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
    }

    @AfterEach
    void stop() throws Exception {
        connector.evictAll();
        if (upstream != null) {
            upstream.close();
        }
    }

    // --- credential placement -----------------------------------------------------------------------------------------

    @Test
    void withNoSettingsTheCredentialIsABearerTokenAsBefore() throws Exception {
        StatelessStubServer.Received call = callThrough(server("mcp.token", null), caller());

        assertThat(call.header("Authorization")).isEqualTo("Bearer s3cr3t");
    }

    @Test
    void aNamedHeaderCarriesTheRawCredentialAndNoAuthorizationIsSent() throws Exception {
        McpUpstreamAuth auth = McpUpstreamAuth.builder().placement(McpCredentialPlacement.HEADER)
                .headerName("X-API-Key").build();

        StatelessStubServer.Received call = callThrough(server("mcp.token", auth), caller());

        assertThat(call.header("X-API-Key")).isEqualTo("s3cr3t");
        assertThat(call.header("Authorization")).isNull();
    }

    @Test
    void aNamedHeaderWithASchemePutsTheSchemeFirst() throws Exception {
        McpUpstreamAuth auth = McpUpstreamAuth.builder().placement(McpCredentialPlacement.HEADER)
                .headerName("Authorization").scheme("Token").build();

        StatelessStubServer.Received call = callThrough(server("mcp.token", auth), caller());

        assertThat(call.header("Authorization")).isEqualTo("Token s3cr3t");
    }

    @Test
    void basicSendsTheUserAndPasswordFromTheSecretStore() throws Exception {
        McpUpstreamAuth auth = McpUpstreamAuth.builder().placement(McpCredentialPlacement.BASIC).build();

        StatelessStubServer.Received call = callThrough(server("mcp.basic", auth), caller());

        assertThat(call.header("Authorization")).isEqualTo("Basic "
                + Base64.getEncoder().encodeToString("alice:pa55".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void basicWithASecretThatIsNotUserColonPasswordIsRefusedAndNothingIsSent() throws Exception {
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        McpUpstreamAuth auth = McpUpstreamAuth.builder().placement(McpCredentialPlacement.BASIC).build();
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server("mcp.token", auth)));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamAuthHeaders.REFUSED_CODE);
        assertThat(upstream.received).isEmpty();
        assertThat(refusal().payload()).containsEntry("reason", "basic_credential_not_user_password")
                .containsEntry("upstream_auth", "basic");
    }

    // --- static and templated headers ---------------------------------------------------------------------------------

    @Test
    void staticSecretAndTemplatedHeadersReachTheServerWithTheCallersValues() throws Exception {
        McpUpstreamAuth auth = McpUpstreamAuth.builder().headers(List.of(
                header("X-Static", McpUpstreamHeader.Kind.LITERAL, "fixed-1"),
                header("X-Tenant-Key", McpUpstreamHeader.Kind.SECRET, "mcp.tenant-key"),
                header("X-User", McpUpstreamHeader.Kind.TEMPLATE, "user:{{user.id}}@{{workspace.id}}"),
                header("X-Tenant", McpUpstreamHeader.Kind.TEMPLATE, "{{claim.tenant}}"))).build();
        McpRequest request = caller();
        request.setUserId("alice");
        request.setCallerClaims(Map.of("tenant", "acme"));

        StatelessStubServer.Received call = callThrough(server("mcp.token", auth), request);

        assertThat(call.header("Authorization")).isEqualTo("Bearer s3cr3t");
        assertThat(call.header("X-Static")).isEqualTo("fixed-1");
        assertThat(call.header("X-Tenant-Key")).isEqualTo("tenant-secret");
        assertThat(call.header("X-User")).isEqualTo("user:alice@ws-1");
        assertThat(call.header("X-Tenant")).isEqualTo("acme");
    }

    @Test
    void aPlaceholderTheCallerHasNoValueForRefusesTheCallAndTheRecordNamesTheHeaderOnly() throws Exception {
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        McpUpstreamAuth auth = McpUpstreamAuth.builder().headers(List.of(
                header("X-Secret", McpUpstreamHeader.Kind.SECRET, "mcp.tenant-key"),
                header("X-Tenant", McpUpstreamHeader.Kind.TEMPLATE, "{{claim.tenant}}"))).build();
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server("mcp.token", auth)));

        McpResponse response = filter.filter(caller(), connector::forward);   // an API key: no claims

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(upstream.received).isEmpty();
        AuditEvent refusal = refusal();
        assertThat(refusal.payload()).containsEntry("reason", "caller_value_missing")
                .containsEntry("header_name", "X-Tenant");
        assertThat(refusal.payload().toString()).doesNotContain("tenant-secret").doesNotContain("s3cr3t");
    }

    @Test
    void aSecretHeaderThatDoesNotResolveRefusesTheCall() throws Exception {
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        McpUpstreamAuth auth = McpUpstreamAuth.builder().headers(List.of(
                header("X-Secret", McpUpstreamHeader.Kind.SECRET, "mcp.missing"))).build();
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server("mcp.token", auth)));

        McpResponse response = filter.filter(caller(), connector::forward);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(upstream.received).isEmpty();
        assertThat(refusal().payload()).containsEntry("reason", "secret_unresolved")
                .containsEntry("header_name", "X-Secret");
    }

    @Test
    void aCallersValueWithALineBreakIsRefusedNotSplitIntoTwoHeaders() throws Exception {
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        McpUpstreamAuth auth = McpUpstreamAuth.builder().headers(List.of(
                header("X-Tenant", McpUpstreamHeader.Kind.TEMPLATE, "{{claim.tenant}}"))).build();
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server("mcp.token", auth)));
        McpRequest request = caller();
        request.setCallerClaims(Map.of("tenant", "acme\r\nX-Injected: 1"));

        McpResponse response = filter.filter(request, connector::forward);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(upstream.received).isEmpty();
    }

    // --- forwarding the client's headers ------------------------------------------------------------------------------

    @Test
    void onlyAnAllowListedClientHeaderReachesTheServer() throws Exception {
        McpUpstreamAuth auth = McpUpstreamAuth.builder().forwardHeaders(List.of("X-Tenant-Id")).build();
        McpRequest request = caller();
        request.setClientHeaders(Map.of("x-tenant-id", "t-42", "x-other", "nope", "x-request-region", "eu"));

        StatelessStubServer.Received call = callThrough(server("mcp.token", auth), request);

        assertThat(call.header("X-Tenant-Id")).isEqualTo("t-42");
        assertThat(call.header("X-Other")).isNull();
        assertThat(call.header("X-Request-Region")).isNull();
    }

    @Test
    void withNoAllowListNoClientHeaderIsForwarded() throws Exception {
        McpRequest request = caller();
        request.setClientHeaders(Map.of("x-tenant-id", "t-42"));

        StatelessStubServer.Received call = callThrough(server("mcp.token", null), request);

        assertThat(call.header("X-Tenant-Id")).isNull();
    }

    // --- the handshake revisions, through the SDK ---------------------------------------------------------------------

    /**
     * On a handshake revision the SDK client is built with its headers fixed. A server with per-caller headers is
     * therefore not pooled: two callers each send their own value, never the first caller's.
     */
    @Test
    void onAHandshakeRevisionEachCallerSendsTheirOwnValue() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        McpUpstreamAuth auth = McpUpstreamAuth.builder().placement(McpCredentialPlacement.HEADER)
                .headerName("X-API-Key").headers(List.of(
                        header("X-User", McpUpstreamHeader.Kind.TEMPLATE, "{{user.id}}"))).build();
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server("mcp.token", auth)));

        McpRequest alice = caller();
        alice.setUserId("alice");
        assertThat(filter.filter(alice, connector::forward).getHttpStatus()).isEqualTo(200);
        StatelessStubServer.Received first = upstream.last("tools/call");
        McpRequest bob = caller();
        bob.setUserId("bob");
        assertThat(filter.filter(bob, connector::forward).getHttpStatus()).isEqualTo(200);
        StatelessStubServer.Received second = upstream.last("tools/call");

        assertThat(first.header("X-API-Key")).isEqualTo("s3cr3t");
        assertThat(first.header("X-User")).isEqualTo("alice");
        assertThat(second.header("X-User")).isEqualTo("bob");
        assertThat(first.header("Authorization")).isNull();
        // Not pooled: every call has its own session, even bob's second, so no call can run on a client that another
        // call built with its own values or that another call is closing.
        McpRequest bobAgain = caller();
        bobAgain.setUserId("bob");
        assertThat(filter.filter(bobAgain, connector::forward).getHttpStatus()).isEqualTo(200);
        assertThat(upstream.count("initialize")).isEqualTo(3);
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    /** Runs a call on 2026-07-28 through the registry filter and the connector, and returns what the server got. */
    private StatelessStubServer.Received callThrough(McpServer server, McpRequest request) throws Exception {
        upstream = new StatelessStubServer(List.of(StatelessStubServer.MODERN));
        server.setUrl(upstream.url());
        when(cache.get("stub", "ws-1")).thenReturn(Optional.of(server));

        McpResponse response = filter.filter(request, connector::forward);

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        return upstream.last("tools/call");
    }

    private AuditEvent refusal() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        return events.getAllValues().stream()
                .filter(e -> McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT.equals(e.eventType()))
                .findFirst().orElseThrow();
    }

    private McpServer server(String credentialRef, McpUpstreamAuth auth) {
        return McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).url(upstream != null ? upstream.url() : null)
                .endpointPath("/mcp").status(McpServerStatus.ACTIVE).authMode(McpAuthMode.STORED)
                .credentialRef(credentialRef).upstreamAuth(auth)
                .toolCatalog(List.of(McpToolDefinition.builder().name("echo").build())).build();
    }

    private static McpRequest caller() {
        return McpRequest.builder().workspaceId("ws-1").serverId("stub").operation("tools/call").toolName("echo")
                .body(new java.util.LinkedHashMap<>(Map.of("name", "echo", "arguments", Map.of())))
                .userId("key-name").apiKeyId("key-1").traceId("t-1").build();
    }

    private static McpUpstreamHeader header(String name, McpUpstreamHeader.Kind kind, String value) {
        return McpUpstreamHeader.builder().name(name).kind(kind).value(value).build();
    }

    /** The loopback egress the other upstream tests use. */
    private static final class RegisteredUpstreamEgressHolder {
        final com.dvarahq.gateway.core.net.RegisteredUpstreamEgress loopback =
                com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests();
    }
}
