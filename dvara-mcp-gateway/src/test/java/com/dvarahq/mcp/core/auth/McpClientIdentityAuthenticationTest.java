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
package com.dvarahq.mcp.core.auth;

import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.filter.McpAuthFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** The client a token was issued to: read, policed, and recorded on the call. */
class McpClientIdentityAuthenticationTest {

    private static final String CIMD = "https://client.example.com/metadata.json";

    private final OAuthTestTokens tokens = new OAuthTestTokens();
    private McpOAuthProperties properties;
    private McpCallerAuthenticator authenticator;
    private AuditWriter audit;
    private final AtomicReference<McpRequest> reached = new AtomicReference<>();
    private final McpFilterChain chain = req -> {
        reached.set(req);
        return McpResponse.builder().httpStatus(200).body(Map.of()).build();
    };

    @BeforeEach
    void setUp() {
        properties = tokens.properties();
        audit = mock(AuditWriter.class);
        authenticator = new McpCallerAuthenticator(mock(ApiKeyRepository.class), properties,
                new McpAccessTokenValidator(properties, tokens.keys()));
        authenticator.setAuditWriter(audit);
    }

    private McpCaller caller(String token) {
        return ((McpAuthOutcome.Authenticated) authenticator.authenticate(token)).caller();
    }

    @Test
    void theClientIsReadFromClientId_thenAzp_thenCid() {
        assertThat(caller(tokens.token(c -> { })).client().clientId()).isEqualTo(CIMD);
        assertThat(caller(tokens.token(c -> c.claim("client_id", null).claim("azp", "oidc-app"))).client().clientId())
                .isEqualTo("oidc-app");
        assertThat(caller(tokens.token(c -> c.claim("client_id", null).claim("cid", "0oaOkta"))).client().clientId())
                .isEqualTo("0oaOkta");
    }

    @Test
    void aMetadataDocumentClient_isRecordedOnTheCall_andOfferedToPolicy() {
        McpAuthFilter filter = new McpAuthFilter(authenticator);

        filter.filter(McpRequest.builder().apiKey(tokens.token(c -> { })).operation("tools/call").build(), chain);

        assertThat(reached.get().getClientId()).isEqualTo(CIMD);
        assertThat(reached.get().getClientRegistration()).isEqualTo("metadata_document");
        assertThat(reached.get().isClientDeprecated()).isFalse();
    }

    @Test
    void aPresumedDynamicClient_getsThrough_markedDeprecated() {
        McpAuthFilter filter = new McpAuthFilter(authenticator);

        filter.filter(McpRequest.builder().apiKey(tokens.token(c -> c.claim("client_id", "dcr-7f2a")))
                .operation("tools/call").build(), chain);

        assertThat(reached.get().getClientRegistration()).isEqualTo("registered");
        assertThat(reached.get().isClientDeprecated()).isTrue();
    }

    @Test
    void aClientOffTheAllowList_is403_audited_andNeverReachesTheChain() {
        properties.getClients().setAllowed(List.of("https://approved.example.com/mcp/"));
        String token = tokens.token(c -> { });

        McpResponse response = new McpAuthFilter(authenticator)
                .filter(McpRequest.builder().apiKey(token).operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("MCP_CLIENT_NOT_ALLOWED");
        assertThat(reached.get()).isNull();
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(events.capture());
        assertThat(events.getValue().eventType()).isEqualTo("MCP_CLIENT_REFUSED");
        assertThat(events.getValue().workspaceId()).isEqualTo("ws-1");
        assertThat(events.getValue().payload())
                .containsEntry("reason", "MCP_CLIENT_NOT_ALLOWED")
                .containsEntry("client_id", CIMD)
                .containsEntry("client_registration", "metadata_document")
                .containsEntry("auth_issuer", OAuthTestTokens.ISSUER_A);
        assertThat(events.getValue().payload().toString()).doesNotContain(token.split("\\.")[2]);
    }

    @Test
    void aClientOnTheAllowList_isAccepted() {
        properties.getClients().setAllowed(List.of(CIMD));

        assertThat(caller(tokens.token(c -> { })).client().allowListed()).isTrue();
        verify(audit, never()).write(any());
    }

    @Test
    void anApiKeyCaller_hasNoClientIdentity() {
        McpCaller keyCaller = new McpCaller(McpCaller.Method.API_KEY, "ws", "k", "id", List.of(), null, null);

        assertThat(keyCaller.client()).isNull();
    }
}
