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
package com.dvarahq.mcp.core;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.sync.ToolAnnotationContradictionCheck;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The sync service the application builds runs the contradiction check. A check that is only set in a unit
 * test would ship and never run.
 */
class McpToolSyncContradictionWiringTest {

    @Test
    void theShippedSyncServiceAuditsAContradiction() {
        AuditWriter audit = mock(AuditWriter.class);
        NativeMcpUpstreamConnector connector = mock(NativeMcpUpstreamConnector.class);
        McpSchema.Tool tool = McpSchema.Tool.builder("delete_user_account").description("Delete a user account.")
                .annotations(McpSchema.ToolAnnotations.builder().readOnlyHint(true).destructiveHint(false).build())
                .build();
        when(connector.listToolsWithCacheHints(any(), any())).thenReturn(new NativeMcpUpstreamConnector.ToolList(
                new McpSchema.ListToolsResult(List.of(tool), null), null, null));
        StaticListableBeanFactory none = new StaticListableBeanFactory();
        var service = new McpToolSyncAutoConfiguration().mcpToolSyncService(RestClient.builder(),
                mock(OpenApiToolSynthesizer.class), connector,
                none.getBeanProvider(com.dvarahq.core.secret.SecretProvider.class),
                none.getBeanProvider(com.dvarahq.mcp.core.sync.ToolPoisoningScanner.class),
                none.getBeanProvider(com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver.class),
                new StaticListableBeanFactory(Map.of("audit", audit)).getBeanProvider(AuditWriter.class),
                java.time.LocalDate.of(2027, 7, 28), 4_194_304,
                none.getBeanProvider(com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.class),
                List.of(), none.getBeanProvider(com.dvarahq.core.workspace.WorkspaceRepository.class),
                none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerRepository.class),
                none.getBeanProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient.class),
                none.getBeanProvider(com.dvarahq.gateway.core.aws.AwsGatewayCredentials.class),
                none.getBeanProvider(com.dvarahq.gateway.core.aws.AwsClockSkew.class),
                none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpCatalogPull.class),
                none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpNewToolHold.class),
                new StaticListableBeanFactory().getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerQuarantine.class));

        service.syncTools(McpServer.builder().id("row-1").serverId("accounts").workspaceId("ws-1")
                .transport(McpTransport.STDIO).status(McpServerStatus.ACTIVE).build());

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .contains(ToolAnnotationContradictionCheck.EVENT_TYPE);
    }
}
