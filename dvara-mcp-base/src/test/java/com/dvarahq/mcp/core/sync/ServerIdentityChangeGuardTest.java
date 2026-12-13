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
package com.dvarahq.mcp.core.sync;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerIdentities;
import com.dvarahq.gateway.core.mcp.McpServerIdentity;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpTransport;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A server republished at the same address is noticed by the identity it reports. The first
 * sync pins its name and version; a different one is held, the server quarantined, and the change audited.
 */
class ServerIdentityChangeGuardTest {

    private final AuditWriter audit = mock(AuditWriter.class);
    private final ServerIdentityChangeGuard guard = new ServerIdentityChangeGuard(audit);

    private static McpServer server() {
        return McpServer.builder().serverId("files").workspaceId("ws-1").url("https://files.example/mcp")
                .transport(McpTransport.STREAMABLE_HTTP).status(McpServerStatus.ACTIVE).build();
    }

    @Test
    void theFirstSyncThatHearsAnIdentityPinsIt() {
        McpServer server = server();

        assertThat(guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"))).isFalse();

        assertThat(server.getPinnedIdentity()).isEqualTo(new McpServerIdentity("files-server", "1.2.0"));
        assertThat(server.getPendingIdentity()).isNull();
        assertThat(server.getStatus()).isEqualTo(McpServerStatus.ACTIVE);
        verify(audit, never()).write(any());
    }

    @Test
    void theSameIdentityChangesNothing() {
        McpServer server = server();
        guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"));

        assertThat(guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"))).isFalse();

        assertThat(server.getStatus()).isEqualTo(McpServerStatus.ACTIVE);
        verify(audit, never()).write(any());
    }

    @Test
    void aNewVersionIsHeldTheServerQuarantinedAndTheChangeAudited() {
        McpServer server = server();
        guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"));

        assertThat(guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.1"))).isTrue();

        assertThat(server.getStatus()).isEqualTo(McpServerStatus.QUARANTINED);
        assertThat(server.getPinnedIdentity().getVersion()).as("the approved identity stays pinned").isEqualTo("1.2.0");
        assertThat(server.getPendingIdentity().getVersion()).isEqualTo("1.2.1");
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("MCP_SERVER_IDENTITY_CHANGED");
        assertThat(event.getValue().workspaceId()).isEqualTo("ws-1");
        assertThat(event.getValue().payload())
                .containsEntry("server_id", "files")
                .containsEntry("action", "QUARANTINED")
                .containsEntry("pinned_name", "files-server")
                .containsEntry("pinned_version", "1.2.0")
                .containsEntry("reported_name", "files-server")
                .containsEntry("reported_version", "1.2.1");
    }

    @Test
    void aDifferentNameIsHeldToo() {
        McpServer server = server();
        guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"));

        assertThat(guard.holdChange(server, McpServerIdentity.of("other-server", "1.2.0"))).isTrue();

        assertThat(server.getPendingIdentity().getName()).isEqualTo("other-server");
        assertThat(server.getStatus()).isEqualTo(McpServerStatus.QUARANTINED);
    }

    @Test
    void theSameHeldChangeOnALaterSyncIsRecordedOnce() {
        McpServer server = server();
        guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"));

        guard.holdChange(server, McpServerIdentity.of("files-server", "2.0.0"));
        guard.holdChange(server, McpServerIdentity.of("files-server", "2.0.0"));

        verify(audit, times(1)).write(any());
        assertThat(server.getStatus()).isEqualTo(McpServerStatus.QUARANTINED);
    }

    @Test
    void aServerThatGoesBackToThePinnedIdentityHasNothingHeld() {
        McpServer server = server();
        guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"));
        guard.holdChange(server, McpServerIdentity.of("files-server", "2.0.0"));

        assertThat(guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"))).isFalse();

        assertThat(server.getPendingIdentity()).isNull();
        assertThat(McpServerIdentities.pending(server)).isFalse();
    }

    @Test
    void aSyncThatHeardNoIdentityLeavesThePinAlone() {
        McpServer server = server();
        guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"));

        assertThat(guard.holdChange(server, null)).isFalse();

        assertThat(server.getPinnedIdentity().getVersion()).isEqualTo("1.2.0");
        assertThat(server.getStatus()).isEqualTo(McpServerStatus.ACTIVE);
    }

    @Test
    void approvingMovesTheHeldIdentityIntoThePin() {
        McpServer server = server();
        guard.holdChange(server, McpServerIdentity.of("files-server", "1.2.0"));
        guard.holdChange(server, McpServerIdentity.of("files-server", "2.0.0"));

        McpServerIdentity approved = McpServerIdentities.approvePending(server);

        assertThat(approved.getVersion()).isEqualTo("2.0.0");
        assertThat(server.getPinnedIdentity().getVersion()).isEqualTo("2.0.0");
        assertThat(server.getPendingIdentity()).isNull();
        assertThat(guard.holdChange(server, McpServerIdentity.of("files-server", "2.0.0")))
                .as("the approved version is no longer a change").isFalse();
    }

    @Test
    void aLongNameIsCutAndABlankOneIsNoIdentity() {
        assertThat(McpServerIdentity.of("x".repeat(500), "1").getName()).hasSize(McpServerIdentity.MAX_LENGTH);
        assertThat(McpServerIdentity.of(" ", null)).isNull();
    }
}
