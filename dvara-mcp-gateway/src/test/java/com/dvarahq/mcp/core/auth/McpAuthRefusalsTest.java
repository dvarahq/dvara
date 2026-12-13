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

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.filter.McpAuthFilter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A caller refused for its scopes, or for sending an API key while the gateway accepts OAuth tokens only, is
 * recorded as {@code MCP_AUTH_REFUSED}. Only a refused OAuth client left a record before.
 */
class McpAuthRefusalsTest {

    private final OAuthTestTokens tokens = new OAuthTestTokens();
    private final AuditWriter audit = mock(AuditWriter.class);

    private McpCallerAuthenticator authenticator(ApiKeyRepository apiKeys, boolean apiKeysEnabled) {
        McpOAuthProperties properties = tokens.properties();
        properties.setApiKeysEnabled(apiKeysEnabled);
        McpCallerAuthenticator authenticator = new McpCallerAuthenticator(apiKeys, properties,
                new McpAccessTokenValidator(properties, tokens.keys()));
        authenticator.setAuditWriter(audit);
        return authenticator;
    }

    private AuditEvent onlyEvent() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, times(1)).write(events.capture());
        return events.getValue();
    }

    @Test
    void aScopeDeniedToolCallIsRecordedWithTheClientAndTheTool() {
        ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
        McpAuthFilter filter = new McpAuthFilter(authenticator(apiKeys, true));
        String token = tokens.token(c -> c.claim("scope", "mcp:read"));

        McpResponse response = filter.filter(McpRequest.builder().apiKey(token).operation("tools/call")
                .toolName("read_file").serverId("fs").traceId("trace-1").build(), req -> {
                    throw new AssertionError("the call reached the chain");
                });

        assertThat(response.getHttpStatus()).isEqualTo(403);
        AuditEvent event = onlyEvent();
        assertThat(event.eventType()).isEqualTo("MCP_AUTH_REFUSED");
        assertThat(event.workspaceId()).isEqualTo("ws-1");
        assertThat(event.payload())
                .containsEntry("reason", "MCP_SCOPE_DENIED")
                .containsEntry("operation", "tools/call")
                .containsEntry("tool_name", "read_file")
                .containsEntry("required_scope", "mcp:call")
                .containsEntry("auth_method", "oauth")
                .containsEntry("auth_issuer", OAuthTestTokens.ISSUER_A)
                .containsEntry("user_id", "alice")
                .containsEntry("client_id", "https://client.example.com/metadata.json")
                .containsEntry("trace_id", "trace-1");
        assertThat(event.payload().values()).doesNotContain(token);
    }

    @Test
    void anApiKeySentWhileKeysAreDisabledIsRecordedByItsId() {
        ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
        String rawKey = ApiKeyGenerator.generatePlaintext();
        when(apiKeys.findByKeyHash(ApiKeyGenerator.hash(rawKey))).thenReturn(Optional.of(ApiKey.builder()
                .id("key-7").workspaceId("ws-key").name("k").status(ApiKeyStatus.ACTIVE).build()));

        McpAuthOutcome outcome = authenticator(apiKeys, false).authenticate(rawKey, "trace-2");

        assertThat(outcome).isInstanceOf(McpAuthOutcome.Refused.class);
        assertThat(((McpAuthOutcome.Refused) outcome).status()).isEqualTo(401);
        AuditEvent event = onlyEvent();
        assertThat(event.eventType()).isEqualTo("MCP_AUTH_REFUSED");
        assertThat(event.workspaceId()).isEqualTo("ws-key");
        assertThat(event.payload())
                .containsEntry("reason", "MCP_TOKEN_INVALID")
                .containsEntry("cause", "api_keys_disabled")
                .containsEntry("api_key_id", "key-7")
                .containsEntry("trace_id", "trace-2");
        assertThat(event.payload().values()).doesNotContain(rawKey);
    }

    @Test
    void anUnknownValueSentWhileKeysAreDisabledIsNotRecorded() {
        ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.empty());

        authenticator(apiKeys, false).authenticate("not-a-key", null);

        verify(audit, never()).write(any());
    }

    @Test
    void aRefusedClientIsStillRecordedAsMcpClientRefused() {
        McpOAuthProperties properties = tokens.properties();
        properties.getClients().setAllowed(List.of("https://other.example.com/metadata.json"));
        McpCallerAuthenticator authenticator = new McpCallerAuthenticator(mock(ApiKeyRepository.class), properties,
                new McpAccessTokenValidator(properties, tokens.keys()));
        authenticator.setAuditWriter(audit);

        authenticator.authenticate(tokens.token(c -> { }), null);

        assertThat(onlyEvent().eventType()).isEqualTo("MCP_CLIENT_REFUSED");
    }

    @Test
    void oneCallerRetryingIsRecordedOncePerMinuteWithACount() {
        AtomicLong now = new AtomicLong(1_000_000);
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(now.get());
            }
        };
        McpAuthRefusals refusals = new McpAuthRefusals(audit, clock);
        Map<String, Object> payload = Map.of("reason", "MCP_SCOPE_DENIED");

        for (int i = 0; i < 5; i++) {
            refusals.record("ws-1", "caller-a", payload);
        }
        refusals.record("ws-1", "caller-b", payload);   // another caller has its own window
        now.addAndGet(McpAuthRefusals.WINDOW_MILLIS);
        refusals.record("ws-1", "caller-a", payload);

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, times(3)).write(events.capture());
        assertThat(events.getAllValues().get(0).payload()).doesNotContainKey("repeats");
        assertThat(events.getAllValues().get(2).payload()).containsEntry("repeats", 4);
    }

    @Test
    void aFailedWriteNeverEscapes() {
        doThrow(new IllegalStateException("down")).when(audit).write(any());

        assertThatCode(() -> new McpAuthRefusals(audit).record("ws-1", "c", Map.of("reason", "X")))
                .doesNotThrowAnyException();
    }
}
