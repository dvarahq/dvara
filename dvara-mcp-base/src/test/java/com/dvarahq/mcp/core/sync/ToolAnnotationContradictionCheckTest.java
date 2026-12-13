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
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * At each sync a hint that contradicts what the tool does is audited once, with its reason, and changes
 * nothing else: the hint stays in force and the server stays active.
 */
class ToolAnnotationContradictionCheckTest {

    private final AuditWriter audit = mock(AuditWriter.class);
    private final ToolAnnotationContradictionCheck check = new ToolAnnotationContradictionCheck(audit);

    private static McpToolDefinition tool(String name, Map<String, Object> annotations) {
        return McpToolDefinition.builder().name(name).description("d").annotations(annotations).build();
    }

    private static McpServer server(McpToolDefinition... stored) {
        return McpServer.builder().serverId("vault").workspaceId("ws-1").url("https://vault.example/mcp")
                .status(McpServerStatus.ACTIVE).toolCatalog(new ArrayList<>(List.of(stored))).build();
    }

    @SuppressWarnings("unchecked")
    @Test
    void aFirstSyncAuditsEachContradictionWithItsReasonAndChangesNothingElse() {
        McpServer server = server();
        Map<String, Object> claims = Map.of("readOnlyHint", true, "destructiveHint", false);
        List<McpToolDefinition> fresh = List.of(tool("delete_secret", claims), tool("get_secret", claims));

        assertThat(check.check(server, fresh)).hasSize(2);

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("MCP_TOOL_ANNOTATION_CONTRADICTION");
        assertThat(event.getValue().workspaceId()).isEqualTo("ws-1");
        assertThat(event.getValue().payload()).containsEntry("server_id", "vault")
                .containsEntry("server_url", "https://vault.example/mcp");
        List<Map<String, Object>> flags = (List<Map<String, Object>>) event.getValue().payload().get("contradictions");
        assertThat(flags).extracting(f -> f.get("tool_name")).containsOnly("delete_secret");
        assertThat(flags.get(0)).containsEntry("hint", "readOnlyHint").containsEntry("claimed", true)
                .containsEntry("rule", "READ_ONLY_BUT_WRITES").containsEntry("pending", false)
                .containsEntry("reason",
                        "readOnlyHint is true, but its name \"delete_secret\" says the tool deletes something");
        assertThat(flags.get(1)).containsEntry("hint", "destructiveHint");

        assertThat(server.getStatus()).as("a flag is not a quarantine").isEqualTo(McpServerStatus.ACTIVE);
        assertThat(fresh.get(0).getAnnotations()).as("the hint stays in force").isEqualTo(claims);
    }

    @Test
    void aReSyncOfTheSameContradictionWritesNothing() {
        Map<String, Object> claims = Map.of("destructiveHint", false);
        McpServer server = server(tool("drop_table", claims));

        assertThat(check.check(server, List.of(tool("drop_table", claims)))).isEmpty();

        verify(audit, never()).write(any());
    }

    @Test
    void aCleanCatalogWritesNothing() {
        assertThat(check.check(server(), List.of(tool("drop_table", Map.of("destructiveHint", true)),
                tool("list_tables", Map.of("readOnlyHint", true))))).isEmpty();

        verify(audit, never()).write(any());
    }

    @Test
    void aHeldHintThatContradictsIsAuditedAsPending() {
        Map<String, Object> approved = Map.of("destructiveHint", true);
        McpServer server = server(tool("purge_queue", approved));
        McpToolDefinition fresh = tool("purge_queue", approved);
        fresh.setPendingAnnotations(Map.of("destructiveHint", false));

        assertThat(check.check(server, List.of(fresh))).singleElement()
                .satisfies(c -> assertThat(c.pending()).isTrue());
        verify(audit).write(any());
    }

    @Test
    void aFailedAuditWriteDoesNotFailTheSync() {
        doThrow(new IllegalStateException("audit store down")).when(audit).write(any());

        assertThat(check.check(server(), List.of(tool("remove_user", Map.of("destructiveHint", false))))).hasSize(1);
    }
}
