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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class A2aAuthFilterTest {

    private final ApiKeyRepository repo = mock(ApiKeyRepository.class);
    private final com.dvarahq.core.workspace.WorkspaceRepository workspaces =
            mock(com.dvarahq.core.workspace.WorkspaceRepository.class);
    private final A2aAuthFilter filter = new A2aAuthFilter(repo, workspaces);
    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

    private static ApiKey key(ApiKeyStatus status) {
        return ApiKey.builder().id("k1").workspaceId("t1").name("ci-bot").status(status).build();
    }

    @Test
    void authorizedBusinessHopKeepsTheActorAndExecutorDistinctAndClearsClientCredentials() {
        var authorizer = mock(com.dvarahq.gateway.core.a2a.A2aBusinessTasks.class);
        var actor = new com.dvarahq.gateway.core.auth.BusinessStreamActor("t1",
                "https://idp.example|binding", java.util.UUID.randomUUID(), java.util.UUID.randomUUID());
        when(authorizer.protects("researcher")).thenReturn(true);
        when(workspaces.findById("t1")).thenReturn(Optional.of(com.dvarahq.core.workspace.Workspace.builder()
                .id("t1").status(com.dvarahq.core.workspace.WorkspaceStatus.ACTIVE).build()));
        var request = A2aRequest.builder().targetAgentId("researcher").operation("message/send")
                .principal("legacy").businessAuthorization("DPoP business").businessProof("proof").build();
        when(authorizer.authorize(request)).thenReturn(Optional.of(actor));
        filter.setBusinessTasks(authorizer);

        var response = filter.filter(request, authorized -> {
            assertThat(authorized.getPrincipal()).isEqualTo(actor.actorId());
            assertThat(authorized.getAuthSubject()).isEqualTo(actor.actorId());
            assertThat(authorized.getCallingAgent()).isEqualTo(actor.agentId().toString());
            assertThat(authorized.getBusinessTaskId()).isEqualTo(actor.taskId());
            assertThat(authorized.getBusinessAuthorization()).isNull();
            assertThat(authorized.getBusinessProof()).isNull();
            assertThat(authorized.getApiKeyId()).isNull();
            return terminal.doFilter(authorized);
        });
        assertThat(response.getHttpStatus()).isEqualTo(200);
    }

    @Test
    void validKey_resolvesWorkspace_andContinues() {
        String raw = "gw_valid_key";
        when(repo.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(key(ApiKeyStatus.ACTIVE)));

        A2aRequest request = A2aRequest.builder().principal(raw).targetAgentId("researcher").build();
        A2aResponse response = filter.filter(request, terminal);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getWorkspaceId()).isEqualTo("t1");
        assertThat(request.getPrincipal()).isEqualTo("ci-bot"); // raw key replaced by resolved identity
        assertThat(request.getApiKeyId()).as("the key's id beside its name").isEqualTo("k1");
    }

    /**
     * The caller's own API key in X-Dvara-Delegated-Authorization would be sent to a DELEGATED peer as a
     * bearer token. Refused with 400 before the hop reaches the registry, and recorded by key id, never the key.
     */
    @Test
    void theCallersOwnKeyAsTheDelegatedTokenIsRefusedAndRecorded() {
        String raw = "gw_valid_key_MARKER";
        when(repo.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(key(ApiKeyStatus.ACTIVE)));
        com.dvarahq.core.audit.AuditWriter audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        A2aAuthFilter audited = new A2aAuthFilter(repo, workspaces);
        audited.setAuditWriter(audit);
        java.util.concurrent.atomic.AtomicBoolean reached = new java.util.concurrent.atomic.AtomicBoolean();

        A2aResponse response = audited.filter(A2aRequest.builder().principal(raw).delegatedToken(raw)
                .targetAgentId("researcher").operation("message/send").traceId("tr-g1").build(), req -> {
                    reached.set(true);
                    return A2aResponse.builder().httpStatus(200).build();
                });

        assertThat(response.getHttpStatus()).isEqualTo(400);
        assertThat(response.getErrorCode()).isEqualTo("A2A_TOKEN_PASSTHROUGH");
        assertThat(reached).as("nothing after the auth filter ran").isFalse();
        org.mockito.ArgumentCaptor<com.dvarahq.core.audit.AuditEvent> event =
                org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        org.mockito.Mockito.verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("A2A_TOKEN_PASSTHROUGH_REFUSED");
        assertThat(event.getValue().workspaceId()).isEqualTo("t1");
        assertThat(event.getValue().payload()).containsEntry("api_key_id", "k1")
                .containsEntry("target_agent_id", "researcher").containsEntry("reason", "passthrough");
        assertThat(String.valueOf(event.getValue().payload())).doesNotContain(raw);
        assertThat(String.valueOf(response.getBody())).doesNotContain(raw);

        // another token in the header is not this refusal's business
        A2aResponse other = filter.filter(A2aRequest.builder().principal(raw).delegatedToken("user-obo-token")
                .targetAgentId("researcher").build(), terminal);
        assertThat(other.getHttpStatus()).isEqualTo(200);
    }

    /**
     * Any other DVARA API key or personal access token in the delegated header is refused too, recorded with
     * reason {@code dvara_credential}, and the value appears in neither the answer nor the record.
     */
    @Test
    void anotherDvaraKeyOrAccessTokenAsTheDelegatedTokenIsRefusedAndRecorded() {
        String raw = "gw_valid_key_MARKER";
        when(repo.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(key(ApiKeyStatus.ACTIVE)));
        String secondKey = ApiKeyGenerator.generatePlaintext();
        String pat = "dvara_pat_" + "0123456789abcdef".repeat(2);
        for (String delegated : java.util.List.of(secondKey, "Bearer " + secondKey, pat)) {
            com.dvarahq.core.audit.AuditWriter audit = mock(com.dvarahq.core.audit.AuditWriter.class);
            A2aAuthFilter audited = new A2aAuthFilter(repo, workspaces);
            audited.setAuditWriter(audit);
            java.util.concurrent.atomic.AtomicBoolean reached = new java.util.concurrent.atomic.AtomicBoolean();

            A2aResponse response = audited.filter(A2aRequest.builder().principal(raw).delegatedToken(delegated)
                    .targetAgentId("researcher").operation("message/send").traceId("tr-3576").build(), req -> {
                        reached.set(true);
                        return A2aResponse.builder().httpStatus(200).build();
                    });

            assertThat(response.getHttpStatus()).isEqualTo(400);
            assertThat(response.getErrorCode()).isEqualTo("A2A_TOKEN_PASSTHROUGH");
            assertThat(reached).isFalse();
            org.mockito.ArgumentCaptor<com.dvarahq.core.audit.AuditEvent> event =
                    org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
            org.mockito.Mockito.verify(audit).write(event.capture());
            assertThat(event.getValue().eventType()).isEqualTo("A2A_TOKEN_PASSTHROUGH_REFUSED");
            assertThat(event.getValue().payload()).containsEntry("reason", "dvara_credential")
                    .containsEntry("api_key_id", "k1");
            String token = delegated.replace("Bearer ", "");
            assertThat(String.valueOf(event.getValue().payload())).doesNotContain(token);
            assertThat(String.valueOf(response.getBody())).doesNotContain(token)
                    .contains("must not be a DVARA API key");
        }
    }

    @Test
    void missingKey_returns401() {
        A2aResponse response = filter.filter(A2aRequest.builder().build(), terminal);
        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("A2A_AUTH_REQUIRED");
    }

    @Test
    void invalidKey_returns401() {
        when(repo.findByKeyHash(org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.empty());
        A2aResponse response = filter.filter(A2aRequest.builder().principal("gw_bad").build(), terminal);
        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("A2A_AUTH_INVALID");
    }

    @Test
    void revokedKey_returns401() {
        String raw = "gw_revoked";
        when(repo.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(key(ApiKeyStatus.REVOKED)));
        A2aResponse response = filter.filter(A2aRequest.builder().principal(raw).build(), terminal);
        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("A2A_AUTH_REVOKED");
    }

    /** /v1 refuses a key past its expiry; the A2A plane served it. */
    @Test
    void expiredKey_returns401Expired_andIsRecorded() {
        String raw = "gw_expired";
        when(repo.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(ApiKey.builder().id("k1")
                .workspaceId("t1").name("ci-bot").keyPrefix("gw_exp").status(ApiKeyStatus.ACTIVE)
                .expiresAt(java.time.Instant.now().minusSeconds(60)).build()));
        com.dvarahq.core.audit.AuditWriter audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        A2aAuthFilter audited = new A2aAuthFilter(repo, workspaces);
        audited.setAuditWriter(audit);

        A2aResponse response = audited.filter(A2aRequest.builder().principal(raw).build(), terminal);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("A2A_AUTH_EXPIRED");
        var event = org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        org.mockito.Mockito.verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("API_KEY_EXPIRED_BLOCK");
        assertThat(event.getValue().workspaceId()).isEqualTo("t1");
        assertThat(event.getValue().payload()).containsEntry("plane", "a2a")
                .containsEntry("error_code", "A2A_AUTH_EXPIRED").containsEntry("key_id", "k1")
                .containsKey("expires_at");
    }

    @Test
    void aKeyWhoseExpiryIsAheadIsServed() {
        String raw = "gw_not_yet_expired";
        when(repo.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(ApiKey.builder().id("k1")
                .workspaceId("t1").name("ci-bot").status(ApiKeyStatus.ACTIVE)
                .expiresAt(java.time.Instant.now().plusSeconds(3600)).build()));

        assertThat(filter.filter(A2aRequest.builder().principal(raw).build(), terminal).getHttpStatus())
                .isEqualTo(200);
    }

    // ---- scopes -----------------------------------------------------------

    private A2aResponse hop(java.util.List<String> scopes, String operation) {
        String raw = "gw_key_" + operation.hashCode();
        when(repo.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(
                ApiKey.builder().id("k1").workspaceId("t1").name("ci-bot")
                        .status(ApiKeyStatus.ACTIVE).scopes(scopes).build()));
        return filter.filter(A2aRequest.builder()
                .principal(raw).targetAgentId("researcher").operation(operation).build(), terminal);
    }

    @Test
    void aReadScopedKeyMayReadTaskStateAndMayNotDispatchAHop() {
        assertThat(hop(java.util.List.of("a2a:read"), "tasks/get").getHttpStatus()).isEqualTo(200);
        assertThat(hop(java.util.List.of("a2a:read"), "tasks/list").getHttpStatus()).isEqualTo(200);

        A2aResponse sent = hop(java.util.List.of("a2a:read"), "message/send");
        assertThat(sent.getHttpStatus()).isEqualTo(403);
        assertThat(sent.getErrorCode()).isEqualTo("A2A_SCOPE_DENIED");
        assertThat(sent.getErrorMessage()).contains("a2a:send");
    }

    @Test
    void cancellingSomebodysTaskNeedsTheSendScope_notTheReadOne() {
        assertThat(hop(java.util.List.of("a2a:read"), "tasks/cancel").getHttpStatus()).isEqualTo(403);
        assertThat(hop(java.util.List.of("a2a:send"), "tasks/cancel").getHttpStatus()).isEqualTo(200);
    }

    @Test
    void registeringAPushUrlNeedsTheSendScope_becauseItIsNotARead() {
        assertThat(hop(java.util.List.of("a2a:read"), "tasks/pushNotificationConfig/get").getHttpStatus())
                .isEqualTo(200);
        assertThat(hop(java.util.List.of("a2a:read"), "tasks/pushNotificationConfig/set").getHttpStatus())
                .as("it registers a URL the gateway will later call")
                .isEqualTo(403);
    }

    @Test
    void anLlmScopedKeyIsRefused_whichIsTheCompatibilityChange() {
        A2aResponse response = hop(java.util.List.of("completions:write"), "message/send");
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_SCOPE_DENIED");
    }

    @Test
    void anUnscopedKeyIsUnrestricted_soNothingUnnarrowedBreaks() {
        assertThat(hop(java.util.List.of(), "message/send").getHttpStatus()).isEqualTo(200);
    }
}