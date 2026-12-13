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
package com.dvarahq.mcp.core.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolCallRecord;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrant;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The stores of a gateway that runs alone. */
class GatewayYamlMcpStoresTest {

    @Test
    void aSavedServerIsKeptInMemory_andFoundByItsName() {
        McpServer server = McpServer.builder().id("default:s").serverId("s").workspaceId("default").build();
        FileMcpServerRepository repository = new FileMcpServerRepository(List.of(server));

        repository.save(server.toBuilder()
                .toolCatalog(List.of(McpToolDefinition.builder().name("t").build())).build());

        assertThat(repository.findByServerIdAndWorkspaceId("s", "default")).get()
                .satisfies(s -> assertThat(s.getToolCatalog()).hasSize(1));
        assertThat(repository.findByWorkspaceId("other")).isEmpty();
        assertThat(repository.deleteById("default:s")).isTrue();
        assertThat(repository.findAll()).isEmpty();
    }

    @Test
    void signInSettingsChangeOnlyInTheFile() {
        FileMcpSignInSettingsRepository repository = new FileMcpSignInSettingsRepository(McpSignInSettings.NONE);
        assertThat(repository.current().settings()).isEqualTo(McpSignInSettings.NONE);
        assertThatThrownBy(() -> repository.save(McpSignInSettings.NONE, "me", 1))
                .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("gateway.yaml");
    }

    @Test
    void aUsersConsentIsKept_andASecondConsentReplacesTheFirst() {
        InMemoryMcpConsentGrantRepository repository = new InMemoryMcpConsentGrantRepository();
        Instant now = Instant.parse("2026-12-12T00:00:00Z");
        McpConsentGrant first = repository.save(new McpConsentGrant(null, "w", "iss", "u", "c",
                List.of(new McpConsentGrant.ServerGrant("s", true, null)), "U", now, now));
        McpConsentGrant second = repository.save(new McpConsentGrant(null, "w", "iss", "u", "c",
                List.of(new McpConsentGrant.ServerGrant("s2", true, null)), "U", now, now));

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(repository.findAll()).singleElement().satisfies(g -> assertThat(g.covers("s2", "x")).isTrue());
        assertThat(repository.find("w", "iss", "u", "c")).isPresent();
        assertThat(repository.delete(first.id())).isTrue();
        assertThat(repository.findAll()).isEmpty();
    }

    @Test
    void aToolCallIsWrittenToTheAuditRecord() {
        List<AuditEvent> written = new ArrayList<>();
        AuditChainMcpToolCallRepository repository = new AuditChainMcpToolCallRepository(written::add);
        McpToolCallRecord record = new McpToolCallRecord();
        record.setId("call-1");
        record.setWorkspaceId("w");
        record.setServerId("s");
        record.setToolName("t");
        record.setPolicyDecision("ALLOW");
        record.setHttpStatus(200);
        record.setLatencyMs(12);
        record.setTags(Map.of("team", "a"));
        record.setTimestamp(Instant.parse("2026-12-12T00:00:00Z"));

        repository.save(record);

        assertThat(written).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo("MCP_TOOL_CALL");
            assertThat(e.workspaceId()).isEqualTo("w");
            assertThat(e.timestamp()).isEqualTo(Instant.parse("2026-12-12T00:00:00Z"));
            assertThat(e.payload()).containsEntry("tool_call_id", "call-1").containsEntry("server_id", "s")
                    .containsEntry("tool_name", "t").containsEntry("policy_decision", "ALLOW")
                    .containsEntry("http_status", 200).containsEntry("latency_ms", 12L)
                    .containsEntry("tags", Map.of("team", "a"));
        });
        assertThat(repository.findAll()).isEmpty();
    }
}
