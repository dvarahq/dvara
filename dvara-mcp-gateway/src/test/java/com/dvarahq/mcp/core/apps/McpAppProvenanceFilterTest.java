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
package com.dvarahq.mcp.core.apps;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Each template served is recorded with what left the gateway. */
class McpAppProvenanceFilterTest {

    private static final String URI = "ui://weather/dashboard";

    private static Map<String, Object> content(String html) {
        return Map.of("uri", URI, "mimeType", McpApps.MIME_TYPE, "text", html, "_meta", Map.of("ui",
                Map.of("csp", Map.of("connectDomains", List.of("https://api.weather.com")),
                        "permissions", Map.of("camera", Map.of()))));
    }

    private static McpRequest read(String pinned) {
        McpServer server = McpServer.builder().serverId("weather").toolCatalog(List.of(McpToolDefinition.builder()
                .name("forecast").ui(Map.of("resourceUri", URI)).uiResourceHash(pinned).build())).build();
        return McpRequest.builder().workspaceId("ws-1").serverId("weather").operation("resources/read")
                .body(Map.of("uri", URI)).resolvedServer(server).mcpClientName("host").traceId("t-1").build();
    }

    @Test
    void theTemplateServedIsRecordedWithItsHashesAndCsp() {
        AuditWriter audit = mock(AuditWriter.class);
        String pinned = McpAppTemplate.of(content("<html>approved</html>")).hash();

        new McpAppProvenanceFilter(audit, Clock.systemUTC()).filter(read(pinned), r -> McpResponse.builder()
                .httpStatus(200).body(Map.of("contents", List.of(content("<html>approved</html>")))).build());

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(McpAppProvenanceFilter.SERVED_EVENT);
        assertThat(event.getValue().workspaceId()).isEqualTo("ws-1");
        assertThat(event.getValue().payload())
                .containsEntry("resource_uri", URI)
                .containsEntry("tool_names", List.of("forecast"))
                .containsEntry("pinned_hash", pinned)
                .containsEntry("served_hash", pinned)
                .containsEntry("modified", false)
                .containsEntry("csp_domains", List.of("https://api.weather.com"))
                .containsEntry("permissions", List.of("camera"))
                .containsEntry("client_name", "host");
    }

    @Test
    void aTemplateTheOutputFiltersChangedIsRecordedAsModified() {
        AuditWriter audit = mock(AuditWriter.class);
        String pinned = McpAppTemplate.of(content("<html>call 555-0100</html>")).hash();

        new McpAppProvenanceFilter(audit, Clock.systemUTC()).filter(read(pinned), r -> McpResponse.builder()
                .httpStatus(200).body(Map.of("contents", List.of(content("<html>call [PHONE]</html>")))).build());

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().payload()).containsEntry("modified", true).containsEntry("pinned_hash", pinned);
    }

    @Test
    void aRefusedReadOrAnotherResourceIsNotRecorded() {
        AuditWriter audit = mock(AuditWriter.class);
        McpAppProvenanceFilter filter = new McpAppProvenanceFilter(audit, Clock.systemUTC());

        filter.filter(read("sha256:x"), r -> McpResponse.builder().httpStatus(403).errorCode("MCP_APP_REFUSED")
                .body(Map.of("error", Map.of())).build());
        filter.filter(McpRequest.builder().workspaceId("ws-1").operation("resources/read")
                .body(Map.of("uri", "file:///a")).build(), r -> McpResponse.builder().httpStatus(200)
                .body(Map.of("contents", List.of(Map.of("uri", "file:///a", "text", "a")))).build());

        verify(audit, never()).write(any());
    }
}
