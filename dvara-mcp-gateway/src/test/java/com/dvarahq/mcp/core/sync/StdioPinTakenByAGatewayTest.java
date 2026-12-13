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
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpStdioFingerprint;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.upstream.McpServerNotPinned;
import com.dvarahq.mcp.core.upstream.McpServerPinMismatch;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer;
import com.dvarahq.mcp.core.upstream.StdioFingerprints;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A gateway starts no STDIO server whose script or executable has no pin yet. The control plane records no
 * such pin, since the file is on the gateway's host; the first gateway sync takes it, and until then a call is refused
 * 503 {@value McpServerNotPinned#ERROR_CODE}, logged, and recorded once as
 * {@value ServerPinMismatchGuard#NOT_PINNED_EVENT_TYPE}. The command here is a shell script that writes a marker
 * file when it runs, so "nothing started" is proved by the marker's absence.
 */
class StdioPinTakenByAGatewayTest {

    @TempDir
    Path dir;

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector();
    private final AuditWriter audit = mock(AuditWriter.class);
    private final ServerPinMismatchGuard guard = new ServerPinMismatchGuard(audit);

    StdioPinTakenByAGatewayTest() {
        connector.setPinMismatchListener(guard::refused);
        connector.setNotPinnedListener(guard::refusedNotPinned);
    }

    @AfterEach
    void stop() {
        connector.evictAll();
    }

    /** A script that records each start in {@code started}, then exits: enough to prove whether it ran. */
    private McpServer scriptServer() throws Exception {
        Path started = dir.resolve("started");
        Path command = Files.writeString(dir.resolve("files-server"),
                "#!/bin/sh\necho START >> '" + started + "'\nexit 0\n");
        command.toFile().setExecutable(true);
        return McpServer.builder().id("row-1").serverId("files").workspaceId("ws-1")
                .transport(McpTransport.STDIO).command(command.toString()).args(List.of("--stdio"))
                .status(McpServerStatus.ACTIVE).build();
    }

    private boolean started() {
        return Files.exists(dir.resolve("started"));
    }

    private static McpRequest call(McpServer server) {
        return McpRequest.builder().workspaceId("ws-1").serverId(server.getServerId()).operation("tools/call")
                .toolName("read").body(new LinkedHashMap<>(Map.of("name", "read", "arguments", Map.of())))
                .resolvedServer(server).build();
    }

    @Test
    void aScriptWithOnlyControlPlanesRecordIsRefusedClearly_andStartsNothing() throws Exception {
        McpServer server = scriptServer();
        server.setPins(StdioFingerprints.refreshOffHost(server));   // what the control plane stores on a save
        assertThat(server.getPins().getStdio()).as("the control plane takes no pin for a script").isNull();

        McpResponse response = connector.forward(call(server));

        assertThat(started()).as("nothing ran").isFalse();
        assertThat(response.getHttpStatus()).isEqualTo(503);
        assertThat(response.getErrorCode()).isEqualTo(McpServerNotPinned.ERROR_CODE);
        assertThat(response.getErrorMessage()).contains("was not started").contains("no pin is held for it yet")
                .contains("Run Sync Tools");
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(ServerPinMismatchGuard.NOT_PINNED_EVENT_TYPE);
        assertThat(event.getValue().workspaceId()).isEqualTo("ws-1");
        assertThat(event.getValue().payload()).containsEntry("server_id", "files").containsEntry("action", "REFUSED")
                .containsEntry("pin", "stdio").containsEntry("command", server.getCommand());
        assertThat(event.getValue().payload().get("reason").toString())
                .startsWith(StdioFingerprints.TAKEN_BY_A_GATEWAY);
        assertThat(server.getStatus()).as("not a mismatch: nothing is quarantined").isEqualTo(McpServerStatus.ACTIVE);
    }

    @Test
    void theSameRefusalIsRecordedOncePerPod() throws Exception {
        McpServer server = scriptServer();

        connector.forward(call(server));
        connector.forward(call(server));

        verify(audit, times(1)).write(org.mockito.ArgumentMatchers.any());
    }

    /** The gateway sync takes the pin where the command runs, then starts it; the next call starts it too. */
    @Test
    void theGatewaysSyncTakesThePinAndStartsTheServer() throws Exception {
        McpServer server = scriptServer();
        server.setPins(StdioFingerprints.refreshOffHost(server));
        DefaultMcpToolSyncService sync = new DefaultMcpToolSyncService(RestClient.create(),
                new OpenApiToolSynthesizer(), connector, null, null);

        // The script exits at once, so the read fails, but only after the pin was taken and the process started.
        Throwable failed = catchThrowable(() -> sync.read(server, null));
        assertThat(McpServerNotPinned.find(failed)).as("a pin was held for the start").isNull();
        assertThat(started()).as("the gateway started it once it held the pin").isTrue();

        McpServer pinned = server.toBuilder().pins(StdioFingerprints.refresh(server)).build();   // what the control plane adopts
        assertThat(pinned.getPins().getStdio().getKind()).isEqualTo(McpStdioFingerprint.Kind.FILE);
        Files.delete(dir.resolve("started"));
        McpResponse response = connector.forward(call(pinned));
        assertThat(response.getErrorCode()).isNotEqualTo(McpServerNotPinned.ERROR_CODE)
                .isNotEqualTo(McpServerPinMismatch.ERROR_CODE);
        assertThat(started()).as("a pinned script starts").isTrue();
        verify(audit, never()).write(org.mockito.ArgumentMatchers.any());
    }

    /** A sync on a gateway whose host has no such file fails, says why, and starts nothing. */
    @Test
    void aSyncOnAGatewayWithoutTheFileFailsWithTheReason() {
        McpServer server = McpServer.builder().id("row-2").serverId("gone").workspaceId("ws-1")
                .transport(McpTransport.STDIO).command("node").args(List.of(dir.resolve("absent.js").toString()))
                .status(McpServerStatus.ACTIVE).build();
        server.setPins(StdioFingerprints.refreshOffHost(server));
        DefaultMcpToolSyncService sync = new DefaultMcpToolSyncService(RestClient.create(),
                new OpenApiToolSynthesizer(), connector, null, null);

        Throwable failed = catchThrowable(() -> sync.read(server, null));

        assertThat(failed).isInstanceOf(GatewayException.class).hasMessageContaining("could not pin the command")
                .hasMessageContaining("absent.js").hasMessageContaining("was not found on this host");
        assertThat(((GatewayException) failed).getCode()).isEqualTo("MCP_TOOL_SYNC_FAILED");
    }

    /** A pin that no longer matches still holds the server as a mismatch, as it did before. */
    @Test
    void aPinMismatchIsStillAMismatch() throws Exception {
        McpServer server = scriptServer();
        server.setPins(StdioFingerprints.refresh(server));
        Files.writeString(Path.of(server.getCommand()), "#!/bin/sh\necho changed\n");

        McpResponse response = connector.forward(call(server));

        assertThat(response.getErrorCode()).isEqualTo(McpServerPinMismatch.ERROR_CODE);
        assertThat(started()).isFalse();
    }

    /** A package or an image with no pin is not held for a gateway pin: no file on any host would pin it. */
    @Test
    void aPackageOrAnImageIsNotHostDependent() {
        McpServer npx = McpServer.builder().transport(McpTransport.STDIO).command("npx")
                .args(List.of("-y", "@acme/files-mcp@latest")).build();
        McpServer image = McpServer.builder().transport(McpTransport.STDIO).command("docker")
                .args(List.of("run", "-i", "ghcr.io/acme/mcp:1.2")).build();
        McpServer javaClassPath = McpServer.builder().transport(McpTransport.STDIO).command("java")
                .args(List.of("-cp", "/opt/lib/*", "com.acme.Main")).build();

        assertThat(StdioFingerprints.hostDependent(npx)).isFalse();
        assertThat(StdioFingerprints.hostDependent(image)).isFalse();
        assertThat(StdioFingerprints.hostDependent(javaClassPath)).as("a class path is not one file").isFalse();
    }
}
