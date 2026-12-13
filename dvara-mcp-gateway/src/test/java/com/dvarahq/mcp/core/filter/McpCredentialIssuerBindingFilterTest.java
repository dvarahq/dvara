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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.mcp.McpAuthMode;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.mcp.core.auth.CredentialIssuerBinding;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An upstream credential is bound to the authorization server that issued it: a token minted by
 * another one is refused at resolution, audited, and never sent.
 */
class McpCredentialIssuerBindingFilterTest {

    private static final String UPSTREAM_AS = "https://github-as.example.com";
    private static RSAKey key;

    private McpServerCache serverCache;
    private AuditWriter audit;
    private McpRegistryFilter filter;
    private final AtomicReference<McpRequest> reached = new AtomicReference<>();
    private final McpFilterChain chain = req -> {
        reached.set(req);
        return McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
    };

    @BeforeAll
    static void keys() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k").generate();
    }

    @BeforeEach
    void setUp() {
        serverCache = mock(McpServerCache.class);
        audit = mock(AuditWriter.class);
        filter = new McpRegistryFilter(serverCache, mock(SecretProvider.class), ObservationRegistry.NOOP);
        filter.setAuditWriter(audit);
    }

    private static String token(String issuer) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), new JWTClaimsSet.Builder()
                    .issuer(issuer).subject("alice").expirationTime(new Date(System.currentTimeMillis() + 60_000))
                    .build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void server(McpAuthMode mode, String credentialIssuer, String storedSecret) {
        McpServer server = McpServer.builder().id("id").serverId("gh").workspaceId("ws")
                .status(McpServerStatus.ACTIVE).url("https://mcp.example.com").authMode(mode)
                .delegatedPassthrough(mode == McpAuthMode.DELEGATED)   // An explicit choice
                .credentialRef(storedSecret != null ? "mcp.gh.token" : null)
                .credentialIssuer(credentialIssuer)
                .toolCatalog(java.util.List.of(com.dvarahq.gateway.core.mcp.McpToolDefinition.builder()
                        .name("search").build()))   // Only a catalogued tool is callable
                .build();
        when(serverCache.get("gh", "ws")).thenReturn(Optional.of(server));
        if (storedSecret != null) {
            filter.setOwnedCredentials(McpRegistryFilterTest.owned("ws", "mcp.gh.token", storedSecret));
        }
    }

    private McpResponse call(String delegatedToken) {
        return filter.filter(McpRequest.builder().serverId("gh").workspaceId("ws").operation("tools/call")
                .toolName("search").traceId("tr").userId("alice").delegatedToken(delegatedToken).build(), chain);
    }

    @Test
    void aDelegatedTokenFromTheBoundIssuer_isForwarded() {
        server(McpAuthMode.DELEGATED, UPSTREAM_AS, null);
        String token = token(UPSTREAM_AS);

        assertThat(call(token).getHttpStatus()).isEqualTo(200);
        assertThat(reached.get().getResolvedCredential()).isEqualTo(token);
        verify(audit, never()).write(any());
    }

    @Test
    void aDelegatedTokenFromAnotherAuthorizationServer_isRefused403_audited_andNeverForwarded() {
        server(McpAuthMode.DELEGATED, UPSTREAM_AS, null);
        String replayed = token("https://other-as.example.com");

        McpResponse response = call(replayed);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("MCP_CREDENTIAL_ISSUER_MISMATCH");
        assertThat(response.getErrorMessage()).contains("https://other-as.example.com").doesNotContain(replayed);
        assertThat(reached.get()).as("never reaches routing").isNull();

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(events.capture());
        AuditEvent event = events.getValue();
        assertThat(event.eventType()).isEqualTo("MCP_CREDENTIAL_REFUSED");
        assertThat(event.payload())
                .containsEntry("server_id", "gh")
                .containsEntry("auth_mode", "delegated")
                .containsEntry("expected_issuer", UPSTREAM_AS)
                .containsEntry("presented_issuer", "https://other-as.example.com");
        assertThat(event.payload().toString()).doesNotContain(replayed.split("\\.")[2]);
    }

    @Test
    void theIssuerComparisonIsExact() {
        server(McpAuthMode.DELEGATED, UPSTREAM_AS, null);

        assertThat(call(token(UPSTREAM_AS + "/")).getHttpStatus()).isEqualTo(403);
    }

    @Test
    void anOpaqueDelegatedToken_onABoundServer_isRefused_becauseItsIssuerCannotBeShown() {
        server(McpAuthMode.DELEGATED, UPSTREAM_AS, null);

        McpResponse response = call("ghp_opaque_personal_access_token");

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorMessage()).contains("not a JWT");
    }

    @Test
    void aStoredCredentialFromAnotherIssuer_isA502_forTheAdministrator() {
        server(McpAuthMode.STORED, UPSTREAM_AS, token("https://old-as.example.com"));

        McpResponse response = call(null);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("MCP_CREDENTIAL_ISSUER_MISMATCH");
        assertThat(reached.get()).isNull();
    }

    @Test
    void aStoredCredentialFromTheBoundIssuer_isUsed() {
        String stored = token(UPSTREAM_AS);
        server(McpAuthMode.STORED, UPSTREAM_AS, stored);

        assertThat(call(null).getHttpStatus()).isEqualTo(200);
        assertThat(reached.get().getResolvedCredential()).isEqualTo(stored);
    }

    @Test
    void anUnboundServer_behavesAsBefore_withAnyCredential() {
        server(McpAuthMode.DELEGATED, null, null);

        assertThat(call("ghp_opaque_personal_access_token").getHttpStatus()).isEqualTo(200);
    }

    @Test
    void theBindingCheckItself() {
        assertThat(CredentialIssuerBinding.check(null, "anything")).isEmpty();
        assertThat(CredentialIssuerBinding.check(UPSTREAM_AS, null)).isEmpty();
        assertThat(CredentialIssuerBinding.check(UPSTREAM_AS, token(UPSTREAM_AS))).isEmpty();
        assertThat(CredentialIssuerBinding.check(UPSTREAM_AS, token("https://x.example.com")))
                .hasValueSatisfying(m -> assertThat(m.presentedIssuer()).isEqualTo("https://x.example.com"));
        assertThat(CredentialIssuerBinding.check(UPSTREAM_AS, "not.a.jwt"))
                .hasValueSatisfying(m -> assertThat(m.presentedIssuer()).isNull());
    }
}
