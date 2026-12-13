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
package com.dvarahq.mcp.server.config;

import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.mcp.core.auth.McpAuthOutcome;
import com.dvarahq.mcp.core.auth.McpCaller;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import com.dvarahq.mcp.server.web.McpSubscriptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a {@code subscriptions/listen} stream asks on every poll. The stream was opened with a credential for
 * one workspace; it ends when that credential no longer authenticates, authenticates for another workspace, or the
 * workspace is suspended.
 */
class SubscriptionCallerCheckTest {

    private McpCallerAuthenticator authenticator;
    private WorkspaceRepository workspaces;
    private McpSubscriptions.CallerCheck check;

    @BeforeEach
    void setUp() {
        authenticator = mock(McpCallerAuthenticator.class);
        workspaces = mock(WorkspaceRepository.class);
        check = NativeMcpServerConfiguration.callerCheck(authenticator, workspaces);
        workspaceIs(WorkspaceStatus.ACTIVE);
    }

    private void authenticatesFor(String workspaceId) {
        when(authenticator.authenticate("dvara_key")).thenReturn(new McpAuthOutcome.Authenticated(
                new McpCaller(McpCaller.Method.API_KEY, workspaceId, "key", "k1", List.of(), null, null)));
    }

    private void workspaceIs(WorkspaceStatus status) {
        when(workspaces.findById("ws-1"))
                .thenReturn(Optional.of(Workspace.builder().id("ws-1").name("w").status(status).build()));
    }

    @Test
    void aValidCredentialForAnActiveWorkspaceKeepsTheStream() {
        authenticatesFor("ws-1");

        assertThat(check.refusal("dvara_key", "ws-1")).isNull();
    }

    @Test
    void aRevokedCredentialEndsIt() {
        when(authenticator.authenticate("dvara_key")).thenReturn(
                new McpAuthOutcome.Refused(401, "MCP_AUTH_REVOKED", "revoked", null, null));

        assertThat(check.refusal("dvara_key", "ws-1")).isEqualTo("MCP_AUTH_REVOKED");
    }

    /**
     * A key that expires while {@code subscriptions/listen} is open ends the stream, saying it expired. The
     * real authenticator, not a mock: before the fix it checked the key's status only, so the stream went on.
     */
    @Test
    void aKeyThatExpiresDuringTheStreamEndsItAsExpired() {
        var key = com.dvarahq.core.apikey.ApiKey.builder().id("k1").name("key").workspaceId("ws-1")
                .keyHash(com.dvarahq.core.apikey.ApiKeyGenerator.hash("dvara_key"))
                .status(com.dvarahq.core.apikey.ApiKeyStatus.ACTIVE)
                .expiresAt(java.time.Instant.now().plusSeconds(3600)).build();
        var keys = mock(com.dvarahq.core.apikey.ApiKeyRepository.class);
        when(keys.findByKeyHash(key.getKeyHash())).thenReturn(Optional.of(key));
        McpSubscriptions.CallerCheck real =
                NativeMcpServerConfiguration.callerCheck(new McpCallerAuthenticator(keys), workspaces);
        assertThat(real.refusal("dvara_key", "ws-1")).isNull();

        key.setExpiresAt(java.time.Instant.now().minusSeconds(1));

        assertThat(real.refusal("dvara_key", "ws-1")).isEqualTo("MCP_AUTH_EXPIRED");
    }

    @Test
    void aCredentialNowForAnotherWorkspaceEndsIt() {
        authenticatesFor("ws-2");

        assertThat(check.refusal("dvara_key", "ws-1")).isEqualTo("MCP_AUTH_REVOKED");
    }

    @Test
    void aSuspendedWorkspaceEndsIt() {
        authenticatesFor("ws-1");
        workspaceIs(WorkspaceStatus.SUSPENDED);

        assertThat(check.refusal("dvara_key", "ws-1")).isEqualTo("MCP_WORKSPACE_SUSPENDED");
    }

    @Test
    void aFailedWorkspaceLookupLetsItGoOnAsTheEndpointFilterDoes() {
        authenticatesFor("ws-1");
        when(workspaces.findById("ws-1")).thenThrow(new IllegalStateException("bundle not loaded"));

        assertThat(check.refusal("dvara_key", "ws-1")).isNull();
    }
}
