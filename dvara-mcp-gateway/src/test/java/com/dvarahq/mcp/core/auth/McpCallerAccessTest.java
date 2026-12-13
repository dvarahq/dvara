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

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.registry.AllowedCallers;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The decision tools/list makes for each server (DvaraNativeMcpHandler.listable): an OAuth caller by
 * its groups or email, an API key caller by its key, nobody unlisted, everybody when the list is empty.
 */
class McpCallerAccessTest {

    private static final McpServer CRM = McpServer.builder().serverId("crm").allowedUsers(
            new AllowedCallers(List.of("analysts"), List.of("priya@bank.example"), null, List.of("k-ci"))).build();

    @Test
    void listingDecisions() {
        McpCaller analyst = new McpCaller(McpCaller.Method.OAUTH, "ws", "u-1", null, List.of(), "iss", "u-1", null,
                Map.of(), List.of("analysts"));
        McpCaller priya = new McpCaller(McpCaller.Method.OAUTH, "ws", "u-2", null, List.of(), "iss", "u-2", null,
                Map.of("email", "Priya@Bank.example"), List.of());
        McpCaller teller = new McpCaller(McpCaller.Method.OAUTH, "ws", "u-3", null, List.of(), "iss", "u-3", null,
                Map.of(), List.of("tellers"));
        McpCaller ci = new McpCaller(McpCaller.Method.API_KEY, "ws", "ci", "k-ci", List.of(), null, null);
        McpCaller app = new McpCaller(McpCaller.Method.API_KEY, "ws", "app", "k-app", List.of(), null, null);
        McpCaller runtimeDiscovery = new McpCaller(McpCaller.Method.SERVICE, "ws", "agents:aw-1", null,
                List.of("mcp:read"), "control-plane", "agents:aw-1", null, Map.of(), List.of(), null, null, true);
        McpCaller runtimeExecution = new McpCaller(McpCaller.Method.SERVICE, "ws", "agents:aw-1", null,
                List.of("mcp:read"), "control-plane", "agents:aw-1", null, Map.of(), List.of(), "loan-onboarding", null,
                true);
        McpCaller idpClientSpoofingRuntimeSubject = new McpCaller(McpCaller.Method.SERVICE, "ws", "agents:x", null,
                List.of("mcp:read"), "outside-idp", "agents:x", null, Map.of(), List.of(), null, null, false);

        assertThat(McpCallerAccess.admits(CRM, McpCallerAccess.of(analyst))).isTrue();
        assertThat(McpCallerAccess.admits(CRM, McpCallerAccess.of(priya))).isTrue();
        assertThat(McpCallerAccess.admits(CRM, McpCallerAccess.of(ci))).isTrue();
        assertThat(McpCallerAccess.admits(CRM, McpCallerAccess.of(teller))).isFalse();
        assertThat(McpCallerAccess.admits(CRM, McpCallerAccess.of(app))).isFalse();
        assertThat(runtimeDiscovery.runtimeCatalogueDiscovery()).isTrue();
        assertThat(runtimeExecution.runtimeCatalogueDiscovery()).isFalse();
        assertThat(idpClientSpoofingRuntimeSubject.runtimeCatalogueDiscovery()).isFalse();
        assertThat(McpCallerAccess.admits(CRM, McpCallerAccess.of((McpCaller) null))).isFalse();
        assertThat(McpCallerAccess.admits(McpServer.builder().serverId("open").build(), McpCallerAccess.of(app)))
                .isTrue();
    }
}
