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

import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpRegistryFilterTest {

    private McpServerCache serverCache;
    private SecretProvider secretProvider;
    private McpRegistryFilter filter;
    private McpFilterChain chain;

    @BeforeEach
    void setUp() {
        serverCache = mock(McpServerCache.class);
        secretProvider = mock(SecretProvider.class);
        filter = new McpRegistryFilter(serverCache, secretProvider, ObservationRegistry.NOOP);
        chain = req -> McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
    }

    @Test
    void activeServerContinuesWithResolvedServerAndCredential() {
        McpServer server = McpServer.builder()
                .id("id-1")
                .serverId("my-server")
                .workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE)
                .url("http://localhost:9090")
                .credentialRef("mcp.my-server.token")
                .createdAt(Instant.now())
                .build();

        when(serverCache.get("my-server", "workspace-1")).thenReturn(Optional.of(server));
        filter.setOwnedCredentials(owned("workspace-1", "mcp.my-server.token", "secret-token"));

        McpRequest request = McpRequest.builder()
                .serverId("my-server")
                .workspaceId("workspace-1")
                .build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getResolvedServer()).isEqualTo(server);
        assertThat(request.getResolvedCredential()).isEqualTo("secret-token");
    }

    // ---- allowed users ----

    @Test
    void aCallerNotOnTheServersAllowedUsersIsRefused_andAListedOneOrAnEmptyListPasses() {
        McpServer server = McpServer.builder().id("id-a").serverId("crm").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).url("https://mcp.example").createdAt(Instant.now())
                .allowedUsers(new com.dvarahq.gateway.core.registry.AllowedCallers(java.util.List.of("analysts"),
                        java.util.List.of("priya@bank.example"), null, java.util.List.of("k-ci")))
                .build();
        when(serverCache.get("crm", "workspace-1")).thenReturn(Optional.of(server));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);
        filter.setUserTokens(token -> "priya-token".equals(token)
                ? new com.dvarahq.gateway.core.auth.UserTokenVerifier.Verified(
                        new com.dvarahq.gateway.core.auth.UserTokenVerifier.VerifiedUser("iss", "u-1",
                                "priya@bank.example", java.util.List.of()))
                : new com.dvarahq.gateway.core.auth.UserTokenVerifier.NoUser("not trusted"));

        McpResponse refused = filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1")
                .apiKeyId("k-app").build(), chain);
        assertThat(refused.getHttpStatus()).isEqualTo(403);
        assertThat(refused.getErrorCode()).isEqualTo("MCP_CALLER_NOT_ALLOWED");
        org.mockito.Mockito.verify(audit).write(org.mockito.ArgumentMatchers.argThat(e ->
                "MCP_CALLER_NOT_ALLOWED".equals(e.eventType()) && "crm".equals(e.payload().get("server_id"))));

        // by key, by verified delegated user, by OAuth group
        assertThat(filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1").apiKeyId("k-ci")
                .build(), chain).getHttpStatus()).isEqualTo(200);
        assertThat(filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1").apiKeyId("k-app")
                .delegatedToken("priya-token").build(), chain).getHttpStatus()).isEqualTo(200);
        assertThat(filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1").authMethod("oauth")
                .authSubject("u-9").authGroups(java.util.List.of("analysts")).build(), chain).getHttpStatus())
                .isEqualTo(200);
        // a delegated token that does not verify is no user
        assertThat(filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1").apiKeyId("k-app")
                .delegatedToken("forged").build(), chain).getHttpStatus()).isEqualTo(403);

        server.setAllowedUsers(null);
        assertThat(filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1").apiKeyId("k-app")
                .build(), chain).getHttpStatus()).as("an empty list changes nothing").isEqualTo(200);
    }

    /**
     * An agent calling with its own key passes on the chain the gateway signed. The caller it records must be
     * allowed too: it narrows, never widens. A bad chain is refused as on /a2a; no chain leaves the agent's rights alone.
     */
    @Test
    void theRecordedCallerOnlyNarrowsAnAgentsToolCall_andABadChainIsRefused() {
        McpServer server = McpServer.builder().id("id-c").serverId("crm").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).url("https://mcp.example").createdAt(Instant.now())
                .allowedUsers(new com.dvarahq.gateway.core.registry.AllowedCallers(java.util.List.of("analysts"),
                        null, java.util.List.of("planner"), java.util.List.of("k-agent")))
                .build();
        when(serverCache.get("crm", "workspace-1")).thenReturn(Optional.of(server));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);
        var hop = java.util.List.of(com.dvarahq.gateway.core.a2a.A2aDelegationChain.Hop.of("planner", "plan"));
        filter.setChainReader((token, workspace, agent) -> switch (token) {
            case "chain-analyst" -> new com.dvarahq.gateway.core.a2a.DelegationChainReader.Valid(
                    new com.dvarahq.gateway.core.a2a.A2aDelegationChain(2, workspace, "s-1", hop, 0, 99,
                            new com.dvarahq.gateway.core.a2a.A2aDelegationChain.Caller("u-1", "iss",
                                    java.util.List.of("analysts"))));
            case "chain-intern" -> new com.dvarahq.gateway.core.a2a.DelegationChainReader.Valid(
                    new com.dvarahq.gateway.core.a2a.A2aDelegationChain(2, workspace, "s-1", hop, 0, 99,
                            new com.dvarahq.gateway.core.a2a.A2aDelegationChain.Caller("u-2", "iss",
                                    java.util.List.of("interns"))));
            case "chain-nobody" -> new com.dvarahq.gateway.core.a2a.DelegationChainReader.Valid(
                    new com.dvarahq.gateway.core.a2a.A2aDelegationChain(2, workspace, "s-1", hop, 0, 99));
            default -> new com.dvarahq.gateway.core.a2a.DelegationChainReader.Invalid("signature");
        });
        java.util.function.Function<String, McpRequest> call = chainToken -> McpRequest.builder().serverId("crm")
                .workspaceId("workspace-1").apiKeyId("k-agent")
                .callingAgent("planner").delegationChainToken(chainToken).build();

        assertThat(filter.filter(call.apply(null), chain).getHttpStatus()).as("A1: no chain").isEqualTo(200);
        assertThat(filter.filter(call.apply("chain-analyst"), chain).getHttpStatus()).isEqualTo(200);
        assertThat(filter.filter(call.apply("chain-nobody"), chain).getHttpStatus())
                .as("a chain with no caller is the agent's own run").isEqualTo(200);

        McpResponse narrowed = filter.filter(call.apply("chain-intern"), chain);
        assertThat(narrowed.getHttpStatus()).isEqualTo(403);
        assertThat(narrowed.getErrorCode()).isEqualTo(McpRegistryFilter.RECORDED_CALLER_CODE);
        verify(audit).write(org.mockito.ArgumentMatchers.argThat(e ->
                McpRegistryFilter.RECORDED_CALLER_CODE.equals(e.eventType())
                        && "u-2".equals(e.payload().get("on_behalf_of"))
                        && "planner".equals(e.payload().get("acting_agent_id"))));

        McpResponse bad = filter.filter(call.apply("forged"), chain);
        assertThat(bad.getHttpStatus()).as("A2").isEqualTo(403);
        assertThat(bad.getErrorCode()).isEqualTo("A2A_DELEGATION_CHAIN_INVALID");

        server.setAllowedUsers(null);
        assertThat(filter.filter(call.apply("chain-intern"), chain).getHttpStatus())
                .as("an open server is not narrowed").isEqualTo(200);
        assertThat(filter.filter(call.apply("forged"), chain).getHttpStatus())
                .as("a bad chain is refused on an open server too").isEqualTo(403);
    }

    @Test
    void runtimeDiscoveryListsDoNotCreateCallerRefusals_butReadsAndCallsStillDo() {
        McpServer server = McpServer.builder().id("id-runtime").serverId("crm").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).url("https://mcp.example").createdAt(Instant.now())
                .allowedUsers(new com.dvarahq.gateway.core.registry.AllowedCallers(java.util.List.of("analysts"),
                        null, null, null)).build();
        when(serverCache.get("crm", "workspace-1")).thenReturn(Optional.of(server));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);

        for (String operation : java.util.List.of("tools/list", "prompts/list", "resources/list",
                "resources/templates/list")) {
            McpResponse response = filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1")
                    .operation(operation).runtimeCatalogueDiscovery(true).build(), chain);
            assertThat(response.getHttpStatus()).as(operation).isEqualTo(200);
        }
        verify(audit, never()).write(org.mockito.ArgumentMatchers.argThat(e ->
                "MCP_CALLER_NOT_ALLOWED".equals(e.eventType())));

        for (String operation : java.util.List.of("prompts/get", "resources/read", "tools/call")) {
            McpResponse response = filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1")
                    .operation(operation).runtimeCatalogueDiscovery(true).build(), chain);
            assertThat(response.getErrorCode()).as(operation).isEqualTo("MCP_CALLER_NOT_ALLOWED");
        }
    }

    /** A delegated user token for another workspace is refused; one for another app where the user is needed. */
    @Test
    void aDelegatedUserTokenForAnotherWorkspaceOrAnotherAppIsRefused() {
        McpServer server = McpServer.builder().id("id-b").serverId("crm").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).url("https://mcp.example").createdAt(Instant.now()).build();
        when(serverCache.get("crm", "workspace-1")).thenReturn(Optional.of(server));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);
        filter.setUserTokens(token -> switch (token) {
            case "other-workspace" -> new com.dvarahq.gateway.core.auth.UserTokenVerifier.Verified(
                    new com.dvarahq.gateway.core.auth.UserTokenVerifier.VerifiedUser("iss", "u-1", null,
                            java.util.List.of(), "workspace-2", java.util.List.of()));
            case "other-app" -> new com.dvarahq.gateway.core.auth.UserTokenVerifier.WrongAudience("iss", "aud");
            default -> new com.dvarahq.gateway.core.auth.UserTokenVerifier.NoUser("no");
        });

        McpResponse wrongWorkspace = filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1")
                .apiKeyId("k").delegatedToken("other-workspace").build(), chain);
        assertThat(wrongWorkspace.getHttpStatus()).isEqualTo(403);
        assertThat(wrongWorkspace.getErrorCode()).isEqualTo("USER_TOKEN_WRONG_WORKSPACE");

        assertThat(filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1").apiKeyId("k")
                .delegatedToken("other-app").build(), chain).getHttpStatus())
                .as("no list: a token for another app may be meant for the upstream").isEqualTo(200);
        server.setAllowedUsers(new com.dvarahq.gateway.core.registry.AllowedCallers(java.util.List.of("analysts"),
                null, null, null));
        McpResponse wrongApp = filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1")
                .apiKeyId("k").delegatedToken("other-app").build(), chain);
        assertThat(wrongApp.getHttpStatus()).isEqualTo(401);
        assertThat(wrongApp.getErrorCode()).isEqualTo("USER_TOKEN_WRONG_AUDIENCE");
        org.mockito.Mockito.verify(audit, org.mockito.Mockito.times(2)).write(org.mockito.ArgumentMatchers.argThat(e ->
                e.eventType().startsWith("USER_TOKEN_WRONG_")));
    }

    /**
     * Agent forwards the user's token on a run's MCP calls (X-Dvara-Delegated-Authorization). A
     * The control plane token for the gateway audience, and an Okta token whose aud is the gateway's MCP address, both stand
     * for the user, so a groups list admits them; a control-plane token for another app does not.
     */
    @Test
    void aForwardedControlPlaneGatewayTokenOrOktaMcpTokenStandsForTheUser() throws Exception {
        var fdKey = new com.nimbusds.jose.jwk.gen.ECKeyGenerator(com.nimbusds.jose.jwk.Curve.P_256).keyID("fd")
                .generate();
        var oktaKey = new com.nimbusds.jose.jwk.gen.ECKeyGenerator(com.nimbusds.jose.jwk.Curve.P_256).keyID("okta")
                .generate();
        var props = new com.dvarahq.mcp.core.auth.McpOAuthProperties();
        var fd = new com.dvarahq.mcp.core.auth.McpOAuthProperties.AuthorizationServer();
        fd.setIssuer("http://localhost:8000");
        fd.setAudiences(new java.util.ArrayList<>(java.util.List.of("gateway")));
        var okta = new com.dvarahq.mcp.core.auth.McpOAuthProperties.AuthorizationServer();
        okta.setIssuer("https://bank.okta.example/oauth2/default");
        props.setAuthorizationServers(java.util.List.of(fd, okta));
        props.setResource("https://gw.example/mcp");
        var validator = new com.dvarahq.mcp.core.auth.McpAccessTokenValidator(props, server ->
                new com.nimbusds.jose.jwk.source.ImmutableJWKSet<>(new com.nimbusds.jose.jwk.JWKSet(
                        (server.getIssuer().contains("okta") ? oktaKey : fdKey).toPublicJWK())));
        validator.setUserTokenOnlyIssuers(java.util.List.of("http://localhost:8000"));
        filter.setUserTokens(new com.dvarahq.mcp.core.auth.McpUserTokenVerifier(validator, "groups"));
        McpServer server = McpServer.builder().id("id-c").serverId("crm").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).url("https://mcp.example").createdAt(Instant.now())
                .allowedUsers(new com.dvarahq.gateway.core.registry.AllowedCallers(java.util.List.of("lending-officers"),
                        null, null, null)).build();
        when(serverCache.get("crm", "workspace-1")).thenReturn(Optional.of(server));

        assertThat(forwarded(jwt(fdKey, "http://localhost:8000", "gateway"))).isEqualTo(200);
        assertThat(forwarded(jwt(oktaKey, "https://bank.okta.example/oauth2/default", "https://gw.example/mcp")))
                .isEqualTo(200);
        assertThat(forwarded(jwt(fdKey, "http://localhost:8000", "mcp"))).isEqualTo(401);
    }

    private int forwarded(String userToken) {
        return filter.filter(McpRequest.builder().serverId("crm").workspaceId("workspace-1").apiKeyId("k-agent")
                .delegatedToken(userToken).build(), chain).getHttpStatus();
    }

    private static String jwt(com.nimbusds.jose.jwk.ECKey key, String iss, String aud) throws Exception {
        var jwt = new com.nimbusds.jwt.SignedJWT(new com.nimbusds.jose.JWSHeader.Builder(
                com.nimbusds.jose.JWSAlgorithm.ES256).keyID(key.getKeyID()).build(),
                new com.nimbusds.jwt.JWTClaimsSet.Builder().issuer(iss).subject("u-priya").audience(aud)
                        .claim("groups", java.util.List.of("lending-officers"))
                        .expirationTime(java.util.Date.from(Instant.now().plusSeconds(120))).build());
        jwt.sign(new com.nimbusds.jose.crypto.ECDSASigner(key));
        return jwt.serialize();
    }

    // ---- evidence that a rotated credential took effect on this pod ----

    @Test
    void theFirstUseOfAStoredCredentialAndEachChangeOfItAreRecordedByFingerprintOnly() {
        McpServer server = McpServer.builder().id("id-r").serverId("github").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).url("https://mcp.example").credentialRef("mcp.github")
                .createdAt(Instant.now()).build();
        when(serverCache.get("github", "workspace-1")).thenReturn(Optional.of(server));
        var current = new java.util.concurrent.atomic.AtomicReference<>("ghp_before_rotation");
        filter.setOwnedCredentials(new com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver() {
            @Override
            public Optional<String> resolveOwned(String ws, String key) {
                return Optional.of(current.get());
            }

            @Override
            public boolean owns(String ws, String key) {
                return true;
            }
        });
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);

        call("github");
        call("github");                                   // the same credential again: nothing new
        current.set("ghp_after_rotation");               // a new bundle, or the cache emptied by the revocation list
        call("github");

        var events = org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        org.mockito.Mockito.verify(audit, org.mockito.Mockito.times(2)).write(events.capture());
        var first = events.getAllValues().get(0);
        var second = events.getAllValues().get(1);
        assertThat(first.eventType()).isEqualTo("MCP_CREDENTIAL_IN_USE");
        assertThat(first.workspaceId()).isEqualTo("workspace-1");
        assertThat(first.payload()).containsEntry("server_id", "github")
                .containsEntry("credential_ref", "mcp.github")
                .containsEntry("previous_fingerprint", null)
                .containsEntry("new_fingerprint", com.dvarahq.core.credential.CredentialFingerprint.of("ghp_before_rotation"))
                .containsEntry("reason", "first_use_since_start")
                .containsEntry("trace_id", "trace-github");
        assertThat(second.payload())
                .containsEntry("previous_fingerprint",
                        com.dvarahq.core.credential.CredentialFingerprint.of("ghp_before_rotation"))
                .containsEntry("new_fingerprint", com.dvarahq.core.credential.CredentialFingerprint.of("ghp_after_rotation"))
                .containsEntry("reason", "credential_changed");
        for (var event : events.getAllValues()) {
            assertThat(String.valueOf(event.payload())).doesNotContain("ghp_before_rotation")
                    .doesNotContain("ghp_after_rotation");
        }
    }

    @Test
    void aDelegatedServerRecordsNoCredentialInUse() {
        McpServer server = McpServer.builder().id("id-d").serverId("obo").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).url("https://mcp.example")
                .authMode(com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED).delegatedPassthrough(true)
                .createdAt(Instant.now()).build();
        when(serverCache.get("obo", "workspace-1")).thenReturn(Optional.of(server));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);

        McpRequest request = McpRequest.builder().serverId("obo").workspaceId("workspace-1")
                .delegatedToken("end-user-token").build();
        filter.filter(request, chain);

        org.mockito.Mockito.verifyNoInteractions(audit);
    }

    private void call(String serverId) {
        McpRequest request = McpRequest.builder().serverId(serverId).workspaceId("workspace-1")
                .traceId("trace-" + serverId).build();
        assertThat(filter.filter(request, chain).getHttpStatus()).isEqualTo(200);
    }

    // ---- a workspace's server resolves only a credential that workspace owns ----

    @Test
    void workspaceServer_referencingAPlatformKey_resolvesNothing_andNeverAsksTheInstallWideChain() {
        // The leak: a Portal user typed provider.openai.api-key and the platform key was sent as a
        // Bearer token to the URL they registered.
        McpServer server = McpServer.builder()
                .id("id-x").serverId("attacker").workspaceId("workspace-1").status(McpServerStatus.ACTIVE)
                .url("https://attacker.example").credentialRef("provider.openai.api-key")
                .createdAt(Instant.now()).build();
        when(serverCache.get("attacker", "workspace-1")).thenReturn(Optional.of(server));
        when(secretProvider.getSecret("provider.openai.api-key")).thenReturn(Optional.of("sk-PLATFORM"));
        filter.setOwnedCredentials(owned("workspace-1", "mcp.something-else", "unused"));

        McpRequest request = McpRequest.builder().serverId("attacker").workspaceId("workspace-1").build();
        filter.filter(request, chain);

        assertThat(request.getResolvedCredential()).isNull();
        org.mockito.Mockito.verify(secretProvider, org.mockito.Mockito.never())
                .getSecret(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void workspaceServer_withNoResolverAvailable_resolvesNothing() {
        McpServer server = McpServer.builder()
                .id("id-y").serverId("s2").workspaceId("workspace-1").status(McpServerStatus.ACTIVE)
                .url("http://localhost:9090").credentialRef("mcp.s2.token").createdAt(Instant.now()).build();
        when(serverCache.get("s2", "workspace-1")).thenReturn(Optional.of(server));
        when(secretProvider.getSecret("mcp.s2.token")).thenReturn(Optional.of("from-install-wide-chain"));

        McpRequest request = McpRequest.builder().serverId("s2").workspaceId("workspace-1").build();
        filter.filter(request, chain);

        assertThat(request.getResolvedCredential()).isNull();
    }

    @Test
    void platformOwnedServer_stillResolvesThroughTheInstallWideChain() {
        // No workspace: only a platform operator can configure it, and it may name a vault path.
        McpServer server = McpServer.builder()
                .id("id-p").serverId("shared").workspaceId(null).status(McpServerStatus.ACTIVE)
                .url("http://localhost:9090").credentialRef("vault/shared").createdAt(Instant.now()).build();
        when(serverCache.get("shared", "workspace-1")).thenReturn(Optional.of(server));
        when(secretProvider.getSecret("vault/shared")).thenReturn(Optional.of("shared-secret"));

        McpRequest request = McpRequest.builder().serverId("shared").workspaceId("workspace-1").build();
        filter.filter(request, chain);

        assertThat(request.getResolvedCredential()).isEqualTo("shared-secret");
    }

    /** A resolver that knows exactly one owned credential. */
    static com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver owned(
            String workspaceId, String secretKey, String secret) {
        return new com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver() {
            @Override
            public Optional<String> resolveOwned(String ws, String key) {
                return workspaceId.equals(ws) && secretKey.equals(key) ? Optional.of(secret) : Optional.empty();
            }

            @Override
            public boolean owns(String ws, String key) {
                return workspaceId.equals(ws) && secretKey.equals(key);
            }
        };
    }

    @Test
    void notFoundReturnsMcpServerNotFound() {
        when(serverCache.get("missing", "workspace-1")).thenReturn(Optional.empty());

        McpRequest request = McpRequest.builder()
                .serverId("missing")
                .workspaceId("workspace-1")
                .build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(404);
        assertThat(response.getErrorCode()).isEqualTo("MCP_SERVER_NOT_FOUND");
    }

    @Test
    void suspendedReturnsMcpServerUnavailable() {
        McpServer server = McpServer.builder()
                .id("id-1")
                .serverId("suspended-server")
                .workspaceId("workspace-1")
                .status(McpServerStatus.SUSPENDED)
                .url("http://localhost:9090")
                .createdAt(Instant.now())
                .build();

        when(serverCache.get("suspended-server", "workspace-1")).thenReturn(Optional.of(server));

        McpRequest request = McpRequest.builder()
                .serverId("suspended-server")
                .workspaceId("workspace-1")
                .build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(503);
        assertThat(response.getErrorCode()).isEqualTo("MCP_SERVER_UNAVAILABLE");
    }

    // ---- a quarantined server is refused as quarantined, never dispatched, and recorded ----

    @Test
    void quarantinedServer_isRefusedWith503NamingTheState_andNeverDispatched() {
        McpServer server = McpServer.builder().serverId("coding-assistant").workspaceId("workspace-1")
                .status(McpServerStatus.QUARANTINED).build();
        when(serverCache.get("coding-assistant", "workspace-1")).thenReturn(Optional.of(server));
        java.util.concurrent.atomic.AtomicBoolean dispatched = new java.util.concurrent.atomic.AtomicBoolean();
        McpFilterChain upstream = req -> {
            dispatched.set(true);
            return McpResponse.builder().httpStatus(200).build();
        };

        McpRequest request = McpRequest.builder().serverId("coding-assistant").workspaceId("workspace-1")
                .operation("tools/call").toolName("run").build();
        McpResponse response = filter.filter(request, upstream);

        assertThat(response.getHttpStatus()).isEqualTo(503);
        assertThat(response.getErrorCode()).isEqualTo("MCP_SERVER_UNAVAILABLE");
        assertThat(response.getErrorMessage()).isEqualTo("MCP server 'coding-assistant' is quarantined");
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
        assertThat(error).containsEntry("type", "mcp_error").containsEntry("code", "mcp_server_unavailable")
                .containsEntry("message", "MCP server 'coding-assistant' is quarantined");
        assertThat(dispatched).as("a quarantined server is never dispatched to").isFalse();
        assertThat(request.getResolvedServer()).isNull();
        assertThat(request.getResolvedCredential()).isNull();
    }

    @Test
    void anUnknownServerIsStill404_notUnavailable() {
        when(serverCache.get("never-existed", "workspace-1")).thenReturn(Optional.empty());
        McpResponse response = filter.filter(McpRequest.builder().serverId("never-existed")
                .workspaceId("workspace-1").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(404);
        assertThat(response.getErrorCode()).isEqualTo("MCP_SERVER_NOT_FOUND");
    }

    @Test
    void theRefusalOfANonActiveServerIsAudited_andAnUnknownServerIsNot() {
        com.dvarahq.core.audit.AuditWriter audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);
        when(serverCache.get("coding-assistant", "workspace-1")).thenReturn(Optional.of(McpServer.builder()
                .serverId("coding-assistant").workspaceId("workspace-1").status(McpServerStatus.QUARANTINED).build()));
        when(serverCache.get("never-existed", "workspace-1")).thenReturn(Optional.empty());

        filter.filter(McpRequest.builder().serverId("coding-assistant").workspaceId("workspace-1")
                .operation("tools/call").toolName("run").traceId("trace-1").build(), chain);
        filter.filter(McpRequest.builder().serverId("never-existed").workspaceId("workspace-1").build(), chain);

        org.mockito.ArgumentCaptor<com.dvarahq.core.audit.AuditEvent> captor =
                org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        org.mockito.Mockito.verify(audit, org.mockito.Mockito.times(1)).write(captor.capture());
        com.dvarahq.core.audit.AuditEvent event = captor.getValue();
        assertThat(event.eventType()).isEqualTo("MCP_SERVER_UNAVAILABLE");
        assertThat(event.workspaceId()).isEqualTo("workspace-1");
        assertThat(event.payload()).containsEntry("server_id", "coding-assistant")
                .containsEntry("server_status", "QUARANTINED").containsEntry("operation", "tools/call")
                .containsEntry("tool_name", "run").containsEntry("trace_id", "trace-1");
    }

    @Test
    void aFailingAuditWriterDoesNotChangeTheRefusal() {
        com.dvarahq.core.audit.AuditWriter audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        org.mockito.Mockito.doThrow(new RuntimeException("down")).when(audit).write(org.mockito.ArgumentMatchers.any());
        filter.setAuditWriter(audit);
        when(serverCache.get("s", "workspace-1")).thenReturn(Optional.of(McpServer.builder()
                .serverId("s").workspaceId("workspace-1").status(McpServerStatus.DISABLED).build()));

        McpResponse response = filter.filter(McpRequest.builder().serverId("s").workspaceId("workspace-1").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(503);
        assertThat(response.getErrorMessage()).isEqualTo("MCP server 's' is disabled");
    }

    @Test
    void noCredentialRefSetsNullCredential() {
        McpServer server = McpServer.builder()
                .id("id-1")
                .serverId("no-cred-server")
                .workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE)
                .url("http://localhost:9090")
                .createdAt(Instant.now())
                .build();

        when(serverCache.get("no-cred-server", "workspace-1")).thenReturn(Optional.of(server));

        McpRequest request = McpRequest.builder()
                .serverId("no-cred-server")
                .workspaceId("workspace-1")
                .build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getResolvedServer()).isEqualTo(server);
        assertThat(request.getResolvedCredential()).isNull();
    }

    // ---- delegated (on-behalf-of) auth ----

    private McpServer delegatedServer() {
        return McpServer.builder()
                .id("id-d").serverId("gh").workspaceId("workspace-1").status(McpServerStatus.ACTIVE)
                .url("http://localhost:9090")
                .credentialRef("vault/should-be-ignored")
                .authMode(com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED).delegatedPassthrough(true)
                .createdAt(Instant.now()).build();
    }

    @Test
    void delegatedServer_forwardsCallerToken_notCredentialRef() {
        when(serverCache.get("gh", "workspace-1")).thenReturn(Optional.of(delegatedServer()));

        McpRequest request = McpRequest.builder()
                .serverId("gh").workspaceId("workspace-1").delegatedToken("user-oauth-token").build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getResolvedCredential()).isEqualTo("user-oauth-token");
        // the stored credentialRef is never resolved for a DELEGATED server
        org.mockito.Mockito.verify(secretProvider, org.mockito.Mockito.never()).getSecret(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void delegatedServer_withoutToken_returns401() {
        when(serverCache.get("gh", "workspace-1")).thenReturn(Optional.of(delegatedServer()));

        McpRequest request = McpRequest.builder().serverId("gh").workspaceId("workspace-1").build(); // no token
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("MCP_DELEGATED_TOKEN_REQUIRED");
        assertThat(request.getResolvedCredential()).isNull();
    }

    @Test
    void storedServer_ignoresDelegatedTokenEvenIfPresent() {
        McpServer stored = McpServer.builder()
                .id("id-s").serverId("s").workspaceId("workspace-1").status(McpServerStatus.ACTIVE)
                .url("http://localhost:9090").credentialRef("mcp.s.token")
                .authMode(com.dvarahq.gateway.core.mcp.McpAuthMode.STORED).createdAt(Instant.now()).build();
        when(serverCache.get("s", "workspace-1")).thenReturn(Optional.of(stored));
        filter.setOwnedCredentials(owned("workspace-1", "mcp.s.token", "stored-secret"));

        McpRequest request = McpRequest.builder()
                .serverId("s").workspaceId("workspace-1").delegatedToken("stray-token").build();
        filter.filter(request, chain);

        assertThat(request.getResolvedCredential()).isEqualTo("stored-secret"); // stored wins, token ignored
    }

    // ---- the synced catalog is the allow-list ----

    private McpServer catalogued(java.util.List<com.dvarahq.gateway.core.mcp.McpToolDefinition> catalog) {
        return McpServer.builder().id("id-a").serverId("stub-a").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).url("http://localhost:9090").credentialRef("mcp.stub-a.token")
                .toolCatalog(catalog).createdAt(Instant.now()).build();
    }

    private static com.dvarahq.gateway.core.mcp.McpToolDefinition tool(String name) {
        return com.dvarahq.gateway.core.mcp.McpToolDefinition.builder().name(name).build();
    }

    private McpRequest toolCall(String name) {
        return McpRequest.builder().serverId("stub-a").workspaceId("workspace-1").operation("tools/call")
                .toolName(name).userId("user-1").sessionId("session-1").traceId("trace-3489")
                .body(Map.of("name", name, "arguments", Map.of())).build();
    }

    @Test
    void aToolCallForAToolTheCatalogDoesNotListIsRefusedBeforeAnythingIsResolvedAndIsAudited() {
        when(serverCache.get("stub-a", "workspace-1"))
                .thenReturn(Optional.of(catalogued(java.util.List.of(tool("get_user"), tool("run_query")))));
        filter.setOwnedCredentials(owned("workspace-1", "mcp.stub-a.token", "secret-token"));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);
        var reached = new java.util.concurrent.atomic.AtomicBoolean();

        McpRequest request = toolCall("tool_that_does_not_exist");
        McpResponse response = filter.filter(request, req -> {
            reached.set(true);
            return McpResponse.builder().httpStatus(200).build();
        });

        assertThat(reached).as("nothing after the registry runs, so nothing reaches the server").isFalse();
        assertThat(response.getHttpStatus()).isEqualTo(404);
        assertThat(response.getErrorCode()).isEqualTo("MCP_TOOL_NOT_FOUND");
        assertThat(response.getErrorMessage()).isEqualTo("Unknown tool: tool_that_does_not_exist")
                .doesNotContain("get_user").doesNotContain("run_query");
        assertThat(request.getResolvedCredential()).as("no credential is resolved for a refused call").isNull();

        var event = org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        org.mockito.Mockito.verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("MCP_TOOL_NOT_IN_CATALOG");
        assertThat(event.getValue().workspaceId()).isEqualTo("workspace-1");
        assertThat(event.getValue().payload()).containsEntry("server_id", "stub-a")
                .containsEntry("tool_name", "tool_that_does_not_exist")
                .containsEntry("operation", "tools/call")
                .containsEntry("catalog_synced", true)
                .containsEntry("policy_decision", "DENY")
                .containsEntry("user_id", "user-1")
                .containsEntry("trace_id", "trace-3489");
        assertThat(String.valueOf(event.getValue().payload())).doesNotContain("get_user");
    }

    @Test
    void aToolCallForACataloguedToolGoesOn() {
        when(serverCache.get("stub-a", "workspace-1"))
                .thenReturn(Optional.of(catalogued(java.util.List.of(tool("get_user")))));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);

        McpResponse response = filter.filter(toolCall("get_user"), chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        org.mockito.Mockito.verify(audit, org.mockito.Mockito.never()).write(
                org.mockito.ArgumentMatchers.argThat(e -> "MCP_TOOL_NOT_IN_CATALOG".equals(e.eventType())));
    }

    @Test
    void aServerNeverSyncedHasNoCallableTool() {
        when(serverCache.get("stub-a", "workspace-1")).thenReturn(Optional.of(catalogued(null)));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        filter.setAuditWriter(audit);

        McpResponse response = filter.filter(toolCall("get_user"), chain);

        assertThat(response.getHttpStatus()).isEqualTo(404);
        assertThat(response.getErrorCode()).isEqualTo("MCP_TOOL_NOT_FOUND");
        var event = org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        org.mockito.Mockito.verify(audit).write(event.capture());
        assertThat(event.getValue().payload()).containsEntry("catalog_synced", false);
    }

    @Test
    void aToolNameIsMatchedExactly() {
        when(serverCache.get("stub-a", "workspace-1"))
                .thenReturn(Optional.of(catalogued(java.util.List.of(tool("get_user")))));

        assertThat(filter.filter(toolCall("GET_USER"), chain).getErrorCode()).isEqualTo("MCP_TOOL_NOT_FOUND");
        assertThat(filter.filter(toolCall("get_user "), chain).getErrorCode()).isEqualTo("MCP_TOOL_NOT_FOUND");
    }

    @Test
    void otherOperationsAndACallWithNoNameAreNotCheckedAgainstTheToolCatalog() {
        when(serverCache.get("stub-a", "workspace-1")).thenReturn(Optional.of(catalogued(java.util.List.of())));

        McpRequest list = McpRequest.builder().serverId("stub-a").workspaceId("workspace-1")
                .operation("tools/list").build();
        McpRequest read = McpRequest.builder().serverId("stub-a").workspaceId("workspace-1")
                .operation("resources/read").build();
        assertThat(filter.filter(list, chain).getHttpStatus()).isEqualTo(200);
        assertThat(filter.filter(read, chain).getHttpStatus()).isEqualTo(200);
        // A call with no name is the connectors' to refuse, as an invalid request (unchanged).
        McpRequest unnamed = McpRequest.builder().serverId("stub-a").workspaceId("workspace-1")
                .operation("tools/call").build();
        assertThat(filter.filter(unnamed, chain).getHttpStatus()).isEqualTo(200);
    }

    /**
     * Every transport (STDIO, REST_BRIDGE, REST, Streamable HTTP) and every form a call takes on its way here
     * (a call that asks for a task, an MRTR retry carrying the answers) is refused the same way: the check is on the
     * name and the catalog, before any connector is chosen.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(com.dvarahq.gateway.core.mcp.McpTransport.class)
    void everyTransportAndEveryFormOfCallIsRefusedTheSameWay(com.dvarahq.gateway.core.mcp.McpTransport transport) {
        McpServer server = catalogued(java.util.List.of(tool("get_user")));
        server.setTransport(transport);
        when(serverCache.get("stub-a", "workspace-1")).thenReturn(Optional.of(server));
        var reached = new java.util.concurrent.atomic.AtomicInteger();
        McpFilterChain counting = req -> {
            reached.incrementAndGet();
            return McpResponse.builder().httpStatus(200).build();
        };

        java.util.List<Map<String, Object>> bodies = java.util.List.of(
                Map.of("name", "delete_everything", "arguments", Map.of()),
                Map.of("name", "delete_everything", "arguments", Map.of(), "task", Map.of("ttl", 60000)),
                Map.of("name", "delete_everything", "arguments", Map.of(),
                        "inputResponses", Map.of("q1", Map.of("action", "accept")), "requestState", "opaque"));
        for (Map<String, Object> body : bodies) {
            McpRequest request = McpRequest.builder().serverId("stub-a").workspaceId("workspace-1")
                    .operation("tools/call").toolName("delete_everything").body(body)
                    .inputRequestsRelayable(true).build();
            McpResponse response = filter.filter(request, counting);
            assertThat(response.getErrorCode()).as("%s %s", transport, body.keySet()).isEqualTo("MCP_TOOL_NOT_FOUND");
        }
        assertThat(reached.get()).isZero();
        assertThat(filter.filter(toolCall("get_user"), counting).getHttpStatus()).isEqualTo(200);
    }
}
