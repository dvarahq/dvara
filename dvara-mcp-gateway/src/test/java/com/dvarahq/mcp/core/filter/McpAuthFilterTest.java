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

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpAuthFilterTest {

    private ApiKeyRepository apiKeyRepository;
    private McpAuthFilter filter;
    private McpFilterChain chain;

    @BeforeEach
    void setUp() {
        apiKeyRepository = mock(ApiKeyRepository.class);
        filter = new McpAuthFilter(apiKeyRepository);
        chain = req -> McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
    }

    @Test
    void validKeyContinuesWithWorkspaceIdSet() {
        String plaintext = ApiKeyGenerator.generatePlaintext();
        String hash = ApiKeyGenerator.hash(plaintext);

        ApiKey apiKey = ApiKey.builder()
                .id("key-1")
                .workspaceId("workspace-1")
                .name("test-key")
                .keyHash(hash)
                .status(ApiKeyStatus.ACTIVE)
                .createdAt(Instant.now())
                .build();

        when(apiKeyRepository.findByKeyHash(hash)).thenReturn(Optional.of(apiKey));

        McpRequest request = McpRequest.builder().apiKey(plaintext).build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getWorkspaceId()).isEqualTo("workspace-1");
        // Everything downstream of authentication names the key by this, so it never has to reach
        // for the raw one: the policy context, the budget lookup and the rate-limit bucket all did,
        // and each was wrong in its own way.
        assertThat(request.getApiKeyId()).isEqualTo("key-1");
        assertThat(request.getApiKeyId()).isNotEqualTo(plaintext);
    }

    @Test
    void missingKeyReturnsMcpAuthRequired() {
        McpRequest request = McpRequest.builder().build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("MCP_AUTH_REQUIRED");
    }

    @Test
    void blankKeyReturnsMcpAuthRequired() {
        McpRequest request = McpRequest.builder().apiKey("  ").build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("MCP_AUTH_REQUIRED");
    }

    @Test
    void invalidHashReturnsMcpAuthInvalid() {
        when(apiKeyRepository.findByKeyHash(any())).thenReturn(Optional.empty());

        McpRequest request = McpRequest.builder().apiKey("gw_invalid_key").build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("MCP_AUTH_INVALID");
    }

    @Test
    void revokedKeyReturnsMcpAuthRevoked() {
        String plaintext = ApiKeyGenerator.generatePlaintext();
        String hash = ApiKeyGenerator.hash(plaintext);

        ApiKey apiKey = ApiKey.builder()
                .id("key-1")
                .workspaceId("workspace-1")
                .name("test-key")
                .keyHash(hash)
                .status(ApiKeyStatus.REVOKED)
                .createdAt(Instant.now())
                .build();

        when(apiKeyRepository.findByKeyHash(hash)).thenReturn(Optional.of(apiKey));

        McpRequest request = McpRequest.builder().apiKey(plaintext).build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("MCP_AUTH_REVOKED");
    }

    // ---- scopes -----------------------------------------------------------

    private String stubKey(java.util.List<String> scopes) {
        String plaintext = ApiKeyGenerator.generatePlaintext();
        String hash = ApiKeyGenerator.hash(plaintext);
        when(apiKeyRepository.findByKeyHash(hash)).thenReturn(Optional.of(ApiKey.builder()
                .id("key-1").workspaceId("workspace-1").name("test-key").keyHash(hash)
                .status(ApiKeyStatus.ACTIVE).scopes(scopes).createdAt(Instant.now()).build()));
        return plaintext;
    }

    @Test
    void aReadScopedKeyMayListToolsAndMayNotCallOne() {
        McpResponse listed = filter.filter(McpRequest.builder()
                .apiKey(stubKey(java.util.List.of("mcp:read"))).operation("tools/list").build(), chain);
        assertThat(listed.getHttpStatus()).isEqualTo(200);

        McpResponse called = filter.filter(McpRequest.builder()
                .apiKey(stubKey(java.util.List.of("mcp:read"))).operation("tools/call").build(), chain);
        assertThat(called.getHttpStatus()).isEqualTo(403);
        assertThat(called.getErrorCode()).isEqualTo("MCP_SCOPE_DENIED");
        assertThat(called.getErrorMessage()).contains("mcp:call");
    }

    @Test
    void anLlmScopedKeyIsRefused_whichIsTheCompatibilityChange() {
        // A key someone narrowed to the LLM plane should not reach this one. Until this check
        // existed it did, because the LLM plane's filter never runs on /mcp/.
        McpResponse response = filter.filter(McpRequest.builder()
                .apiKey(stubKey(java.util.List.of("completions:write"))).operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("MCP_SCOPE_DENIED");
    }

    @Test
    void anUnscopedKeyIsUnrestricted_soNothingUnnarrowedBreaks() {
        McpResponse response = filter.filter(McpRequest.builder()
                .apiKey(stubKey(java.util.List.of())).operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aScopeRefusalIs403NotAnother401_becauseTheCallerDidAuthenticate() {
        McpResponse response = filter.filter(McpRequest.builder()
                .apiKey(stubKey(java.util.List.of("mcp:read"))).operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus())
                .as("401 would tell a caller to fix its credential; the credential is fine")
                .isEqualTo(403);
    }

    // ---- the delegated header --------------------------------------

    /**
     * Any DVARA API key or personal access token in the delegated header is refused with 400 before anything
     * goes upstream, and recorded once by key id and reason, never the value. Only the caller's own credential was
     * refused before.
     */
    @Test
    void aDvaraCredentialInTheDelegatedHeaderIsRefusedAndRecorded() {
        String own = stubKey(java.util.List.of());
        String second = ApiKeyGenerator.generatePlaintext();
        String pat = "dvara_pat_" + "0123456789abcdef".repeat(2);
        record Case(String delegated, String reason) { }
        for (Case c : java.util.List.of(new Case(own, "passthrough"), new Case(second, "dvara_credential"),
                new Case("Bearer " + second, "dvara_credential"), new Case(pat, "dvara_credential"))) {
            com.dvarahq.core.audit.AuditWriter audit = mock(com.dvarahq.core.audit.AuditWriter.class);
            com.dvarahq.mcp.core.auth.McpCallerAuthenticator authenticator =
                    new com.dvarahq.mcp.core.auth.McpCallerAuthenticator(apiKeyRepository);
            authenticator.setAuditWriter(audit);
            java.util.concurrent.atomic.AtomicBoolean reached = new java.util.concurrent.atomic.AtomicBoolean();

            McpResponse response = new McpAuthFilter(authenticator).filter(McpRequest.builder().apiKey(own)
                    .delegatedToken(c.delegated()).operation("tools/call").traceId("tr-3576").build(), req -> {
                        reached.set(true);
                        return McpResponse.builder().httpStatus(200).build();
                    });

            assertThat(response.getHttpStatus()).as(c.reason()).isEqualTo(400);
            assertThat(response.getErrorCode()).isEqualTo("MCP_TOKEN_PASSTHROUGH");
            assertThat(reached).as("nothing after the auth filter ran").isFalse();
            org.mockito.ArgumentCaptor<com.dvarahq.core.audit.AuditEvent> event =
                    org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
            org.mockito.Mockito.verify(audit).write(event.capture());
            assertThat(event.getValue().eventType()).isEqualTo("MCP_TOKEN_PASSTHROUGH_REFUSED");
            assertThat(event.getValue().workspaceId()).isEqualTo("workspace-1");
            assertThat(event.getValue().payload()).containsEntry("reason", c.reason())
                    .containsEntry("api_key_id", "key-1").containsEntry("operation", "tools/call");
            String token = c.delegated().replace("Bearer ", "");
            assertThat(String.valueOf(event.getValue().payload())).doesNotContain(token).doesNotContain(own);
            assertThat(String.valueOf(response.getBody())).doesNotContain(token).doesNotContain(own);
        }
    }

    @Test
    void anOrdinaryUpstreamTokenInTheDelegatedHeaderIsSentOn() {
        McpRequest request = McpRequest.builder().apiKey(stubKey(java.util.List.of()))
                .delegatedToken("eyJhbGciOiJSUzI1NiJ9.e30.sig").operation("tools/call").build();

        assertThat(filter.filter(request, chain).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aServiceCallMakesTheVerifiedDelegatedUsersSubjectAndGroupsAvailableToPolicy() {
        String serviceToken = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJhZ2VudHM6YXctYmFuay0xIn0.c2ln";
        var authenticator = new com.dvarahq.mcp.core.auth.McpCallerAuthenticator(apiKeyRepository);
        authenticator.setServiceTokens(token -> serviceToken.equals(token)
                ? new com.dvarahq.gateway.core.auth.ServiceTokenVerifier.Service(
                        new com.dvarahq.gateway.core.auth.ServiceTokenVerifier.ServiceCaller(
                                "https://control-plane.example", "agents:aw-bank-1", null, "retail-lending",
                                List.of("mcp:read", "mcp:call"), "loan-onboarding"))
                : new com.dvarahq.gateway.core.auth.ServiceTokenVerifier.NotService());
        authenticator.setUserTokens(token -> "bruno-token".equals(token)
                ? new com.dvarahq.gateway.core.auth.UserTokenVerifier.Verified(
                        new com.dvarahq.gateway.core.auth.UserTokenVerifier.VerifiedUser(
                                "https://bank-idp.example", "u-bruno", "bruno@bank.demo",
                                List.of("lending-officers"), "retail-lending", List.of(), List.of()))
                : new com.dvarahq.gateway.core.auth.UserTokenVerifier.NoUser("unknown"));
        McpRequest request = McpRequest.builder().apiKey(serviceToken).delegatedToken("bruno-token")
                .operation("tools/call").serverId("onboarding").toolName("create_customer").build();

        McpResponse response = new McpAuthFilter(authenticator).filter(request,
                authenticated -> McpResponse.builder().httpStatus(200).build());

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getAuthSubject()).isEqualTo("u-bruno");
        assertThat(request.getAuthGroups()).containsExactly("lending-officers");
        assertThat(request.getCallingAgent()).isEqualTo("loan-onboarding");
        assertThat(request.getCallerPrincipal()).isEqualTo("service:agents:aw-bank-1");
    }
}
