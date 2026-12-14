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

import com.dvarahq.a2a.core.A2aAuthRefusals;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.auth.ServiceTokenVerifier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every caller credential the A2A auth step refuses is recorded as {@code A2A_AUTH_REFUSED}, once per caller and
 * reason a minute, by identifiers only. The filter runs on every A2A doorway, so this is each doorway's record.
 */
class A2aAuthRefusalAuditTest {

    private final ApiKeyRepository keys = mock(ApiKeyRepository.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

    private static String jwt(String claims) {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString("{\"alg\":\"ES256\"}".getBytes()) + "." + b64.encodeToString(claims.getBytes())
                + ".c2ln";
    }

    private static final String EXPIRED = jwt("{\"sub\":\"agents:aw-1\",\"jti\":\"tok-expired-1\",\"client_id\":\"aw\","
            + "\"workspace\":\"victim-ws\"}");
    private static final String AUDIENCE = jwt("{\"sub\":\"agents:aw-1\",\"jti\":\"tok-aud-1\"}");
    private static final String NO_WORKSPACE = jwt("{\"sub\":\"agents:aw-1\"}");
    private static final String NARROW = jwt("{\"sub\":\"narrow\"}");

    private A2aAuthFilter filter() {
        when(keys.findByKeyHash(any())).thenReturn(Optional.empty());
        A2aAuthFilter filter = new A2aAuthFilter(keys, mock(com.dvarahq.core.workspace.WorkspaceRepository.class));
        filter.setAuditWriter(audit);
        filter.setServiceTokens(token -> {
            if (token.equals(EXPIRED)) {
                return new ServiceTokenVerifier.Refused(ServiceTokenVerifier.INVALID,
                        "The service token is not valid: Token has expired");
            }
            if (token.equals(AUDIENCE)) {
                return new ServiceTokenVerifier.Refused(ServiceTokenVerifier.INVALID,
                        "The service token was not issued for this gateway: aud names another app");
            }
            if (token.equals(NO_WORKSPACE)) {
                return new ServiceTokenVerifier.Refused(ServiceTokenVerifier.INVALID, "The service token names no workspace");
            }
            if (token.equals(NARROW)) {
                return new ServiceTokenVerifier.Service(new ServiceTokenVerifier.ServiceCaller("http://fd",
                        "agents:aw-2", "aw-client", "retail", List.of("a2a:send:card-limits"), null));
            }
            return new ServiceTokenVerifier.NotService();
        });
        return filter;
    }

    private AuditEvent only() {
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(A2aAuthRefusals.EVENT);
        return event.getValue();
    }

    private static A2aRequest request(String credential) {
        return A2aRequest.builder().principal(credential).targetAgentId("researcher").operation("message/send")
                .traceId("tr-4078").build();
    }

    @Test
    void noCredentialIsRecordedPlatformLevel() {
        A2aResponse response = filter().filter(request(null), terminal);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("A2A_AUTH_REQUIRED");
        AuditEvent event = only();
        assertThat(event.workspaceId()).isNull();
        assertThat(event.payload()).containsEntry("reason", "missing").containsEntry("error_code", "A2A_AUTH_REQUIRED")
                .containsEntry("plane", "a2a").containsEntry("operation", "message/send")
                .containsEntry("target_agent_id", "researcher").containsEntry("trace_id", "tr-4078")
                .doesNotContainKey("credential_fingerprint");
    }

    @Test
    void anUnknownKeyIsRecordedByFingerprintNeverTheKey() {
        String raw = ApiKeyGenerator.generatePlaintext();
        A2aResponse response = filter().filter(request(raw), terminal);

        assertThat(response.getErrorCode()).isEqualTo("A2A_AUTH_INVALID");
        AuditEvent event = only();
        assertThat(event.workspaceId()).isNull();
        assertThat(event.payload()).containsEntry("reason", "unknown").containsEntry("auth_method", "api_key");
        assertThat((String) event.payload().get("credential_fingerprint")).matches("sha256:[0-9a-f]{12}");
        assertThat(String.valueOf(event.payload())).doesNotContain(raw).doesNotContain(raw.substring(3));
    }

    @Test
    void aRefusedServiceTokenNamesItsReasonAndJti_andItsWorkspaceClaimAttributesNothing() {
        A2aResponse response = filter().filter(request(EXPIRED), terminal);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        AuditEvent event = only();
        assertThat(event.workspaceId()).as("an unverified workspace claim is not trusted").isNull();
        assertThat(event.payload()).containsEntry("reason", "expired").containsEntry("auth_method", "service_token")
                .containsEntry("token_jti", "tok-expired-1").containsEntry("client_id", "aw");
        assertThat(String.valueOf(event.payload())).doesNotContain(EXPIRED).doesNotContain("victim-ws");
    }

    @Test
    void eachServiceTokenRefusalHasItsOwnReason() {
        A2aAuthFilter filter = filter();
        filter.filter(request(AUDIENCE), terminal);
        filter.filter(request(NO_WORKSPACE), terminal);

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeast(2)).write(events.capture());
        assertThat(events.getAllValues()).extracting(e -> e.payload().get("reason"))
                .containsExactly("wrong_audience", "no_workspace");
    }

    @Test
    void aScopeRefusalIsRecordedInTheKeysWorkspace() {
        String raw = "gw_scoped_key";
        when(keys.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(ApiKey.builder().id("k-mcp")
                .workspaceId("ws-1").name("mcp-only").scopes(List.of("mcp:read")).status(ApiKeyStatus.ACTIVE).build()));
        A2aAuthFilter filter = new A2aAuthFilter(keys, mock(com.dvarahq.core.workspace.WorkspaceRepository.class));
        filter.setAuditWriter(audit);

        A2aResponse response = filter.filter(request(raw), terminal);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_SCOPE_DENIED");
        AuditEvent event = only();
        assertThat(event.workspaceId()).isEqualTo("ws-1");
        assertThat(event.payload()).containsEntry("reason", "insufficient_scope").containsEntry("api_key_id", "k-mcp")
                .containsEntry("required_scope", "a2a:send").containsEntry("error_code", "A2A_SCOPE_DENIED");
    }

    @Test
    void aTokenNarrowedToOtherAgentsIsRecordedInItsWorkspace() {
        A2aResponse response = filter().filter(request(NARROW), terminal);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        AuditEvent event = only();
        assertThat(event.workspaceId()).isEqualTo("retail");
        assertThat(event.payload()).containsEntry("reason", "agent_not_in_scope")
                .containsEntry("api_key_id", "service:agents:aw-2").containsEntry("client_id", "aw-client")
                .containsEntry("required_scope", "a2a:send:researcher");
    }

    @Test
    void aRetriedRefusalIsCountedNotRewritten() {
        A2aAuthFilter filter = filter();
        String raw = ApiKeyGenerator.generatePlaintext();
        for (int i = 0; i < 50; i++) {
            assertThat(filter.filter(request(raw), terminal).getHttpStatus()).isEqualTo(401);
        }
        only();
    }

    @Test
    void anAcceptedCallerOrARevokedKeyWritesNoA2aAuthRefusal() {
        String raw = "gw_ok";
        when(keys.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(ApiKey.builder().id("k1")
                .workspaceId("ws-1").name("ok").status(ApiKeyStatus.ACTIVE).build()));
        String revoked = "gw_revoked";
        when(keys.findByKeyHash(ApiKeyGenerator.hash(revoked))).thenReturn(Optional.of(ApiKey.builder().id("k2")
                .workspaceId("ws-1").name("old").status(ApiKeyStatus.REVOKED).build()));
        A2aAuthFilter filter = new A2aAuthFilter(keys, mock(com.dvarahq.core.workspace.WorkspaceRepository.class));
        filter.setAuditWriter(audit);

        assertThat(filter.filter(request(raw), terminal).getHttpStatus()).isEqualTo(200);
        assertThat(filter.filter(request(revoked), terminal).getErrorCode()).isEqualTo("A2A_AUTH_REVOKED");

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeast(0)).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .as("a revoked key keeps its own event, and only that").containsExactly("API_KEY_REVOKED_BLOCK");
    }

    @Test
    void noAuditWriterRecordsNothingAndRefusesTheSame() {
        when(keys.findByKeyHash(any())).thenReturn(Optional.empty());
        A2aAuthFilter filter = new A2aAuthFilter(keys, mock(com.dvarahq.core.workspace.WorkspaceRepository.class));
        assertThat(filter.filter(request("gw_x"), terminal).getHttpStatus()).isEqualTo(401);
        verify(audit, never()).write(any());
    }

    @Test
    void aFailingAuditWriteDoesNotChangeTheRefusal() {
        org.mockito.Mockito.doThrow(new IllegalStateException("spool full")).when(audit).write(any());
        assertThat(filter().filter(request("gw_x"), terminal).getErrorCode()).isEqualTo("A2A_AUTH_INVALID");
    }
}
