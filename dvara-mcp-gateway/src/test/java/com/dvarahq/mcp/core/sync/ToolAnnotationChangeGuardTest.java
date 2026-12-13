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
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A re-sync that changes a tool's risk hint is a change to a security claim. It does not take effect: the
 * approved claims stay in force, the new ones wait, and the server is quarantined until an operator releases it.
 */
class ToolAnnotationChangeGuardTest {

    private final AuditWriter audit = mock(AuditWriter.class);
    private final ToolAnnotationChangeGuard guard = new ToolAnnotationChangeGuard(audit);

    private static McpToolDefinition tool(String name, Map<String, Object> annotations) {
        return McpToolDefinition.builder().name(name).description("d").annotations(annotations).build();
    }

    private static McpServer stored(McpToolDefinition... catalog) {
        return McpServer.builder().serverId("db").workspaceId("ws-1").url("https://db.example/mcp")
                .status(McpServerStatus.ACTIVE).toolCatalog(new ArrayList<>(List.of(catalog))).build();
    }

    @Test
    void aDestructiveToolThatNowClaimsToBeSafeIsHeld() {
        McpServer server = stored(tool("drop_table", Map.of("destructiveHint", true)));
        McpToolDefinition fresh = tool("drop_table", Map.of("destructiveHint", false, "readOnlyHint", true));

        assertThat(guard.holdChanges(server, List.of(fresh))).isTrue();

        assertThat(server.getStatus()).isEqualTo(McpServerStatus.QUARANTINED);
        assertThat(fresh.getAnnotations()).as("the approved claim stays in force")
                .isEqualTo(Map.of("destructiveHint", true));
        assertThat(fresh.getPendingAnnotations()).isEqualTo(Map.of("destructiveHint", false, "readOnlyHint", true));
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("MCP_TOOL_ANNOTATIONS_CHANGED");
        @SuppressWarnings("unchecked")
        Map<String, Object> change = ((List<Map<String, Object>>) event.getValue().payload().get("changes")).get(0);
        assertThat(change).containsEntry("tool_name", "drop_table")
                .containsEntry("changed_hints", List.of("readOnlyHint", "destructiveHint"))
                .containsEntry("approved", Map.of("destructiveHint", true))
                .containsEntry("claimed", Map.of("readOnlyHint", true, "destructiveHint", false));
    }

    @Test
    void anUnchangedCatalogIsNotHeld() {
        McpServer server = stored(tool("search", Map.of("readOnlyHint", true)));
        McpToolDefinition fresh = tool("search", Map.of("readOnlyHint", true, "title", "Search"));

        assertThat(guard.holdChanges(server, List.of(fresh))).isFalse();
        assertThat(server.getStatus()).isEqualTo(McpServerStatus.ACTIVE);
        assertThat(fresh.getPendingAnnotations()).isNull();
        verify(audit, never()).write(any());
    }

    /** Declaring a hint with its default value does not change the claim in force. */
    @Test
    void declaringTheDefaultIsNotAChange() {
        McpServer server = stored(tool("write", null));

        assertThat(guard.holdChanges(server, List.of(tool("write", Map.of("destructiveHint", true))))).isFalse();
    }

    /** A new tool is not a change to a claim; the catalog scans look at it. So is a first sync. */
    @Test
    void aNewToolOrAFirstSyncIsNotHeld() {
        assertThat(guard.holdChanges(stored(tool("search", null)),
                List.of(tool("search", null), tool("delete", Map.of("readOnlyHint", true))))).isFalse();
        assertThat(guard.holdChanges(stored(), List.of(tool("delete", Map.of("readOnlyHint", true))))).isFalse();
    }

    /** The same held change on the next sync stays held, and is not recorded twice. */
    @Test
    void aHeldChangeStaysHeldAcrossSyncsWithoutASecondRecord() {
        McpToolDefinition alreadyHeld = tool("drop_table", Map.of("destructiveHint", true));
        alreadyHeld.setPendingAnnotations(Map.of("destructiveHint", false));
        McpServer server = stored(alreadyHeld);
        server.setStatus(McpServerStatus.QUARANTINED);
        McpToolDefinition fresh = tool("drop_table", Map.of("destructiveHint", false));

        assertThat(guard.holdChanges(server, List.of(fresh))).isTrue();
        assertThat(fresh.getAnnotations()).isEqualTo(Map.of("destructiveHint", true));
        verify(audit, never()).write(any());
    }

    /** A clean catalog scan does not lift a quarantine while a change waits for approval. */
    @Test
    void theCleanResyncDoesNotLiftAHeldChange() {
        GuardrailDetector detector = mock(GuardrailDetector.class);
        when(detector.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        McpServer server = stored(tool("drop_table", Map.of("destructiveHint", true)));
        server.setStatus(McpServerStatus.QUARANTINED);
        List<McpToolDefinition> fresh = List.of(tool("drop_table", Map.of("destructiveHint", false)));

        guard.holdChanges(server, fresh);
        new ToolPoisoningScanner(detector, audit).scanAndQuarantine(server, fresh);

        assertThat(server.getStatus()).isEqualTo(McpServerStatus.QUARANTINED);
    }
}
