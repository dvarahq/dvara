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
package com.dvarahq.mcp.server.web;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.registry.AllowedCallers;
import com.dvarahq.mcp.core.auth.McpCaller;
import com.dvarahq.mcp.core.auth.McpCallerAccess;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DvaraNativeMcpHandlerCatalogueDiscoveryTest {

    private static final McpServer GROUP_ONLY = McpServer.builder().serverId("salesforce")
            .allowedUsers(new AllowedCallers(List.of("lending-officers"), null, null, null)).build();

    @Test
    void anEnrolledRuntimeCanDiscoverAGroupLimitedCatalogueButCannotUseItAsThatIdentity() {
        McpCaller discovery = service("agents:aw-bank-1", null);

        assertThat(DvaraNativeMcpHandler.allowedUsersPermitListing(discovery, GROUP_ONLY)).isTrue();
        assertThat(McpCallerAccess.admits(GROUP_ONLY, McpCallerAccess.of(discovery))).isFalse();
    }

    @Test
    void executionAndOtherServiceCallersStillNeedAnAllowedIdentity() {
        assertThat(DvaraNativeMcpHandler.allowedUsersPermitListing(
                service("agents:aw-bank-1", "loan-onboarding"), GROUP_ONLY)).isFalse();
        assertThat(DvaraNativeMcpHandler.allowedUsersPermitListing(
                service("reporting-client", null), GROUP_ONLY)).isFalse();
        assertThat(DvaraNativeMcpHandler.allowedUsersPermitListing(
                serviceFromIdentityProvider("agents:x"), GROUP_ONLY)).isFalse();
    }

    private static McpCaller service(String subject, String agent) {
        return new McpCaller(McpCaller.Method.SERVICE, "ws", subject, null, List.of("mcp:read"), "control-plane",
                subject, null, Map.of(), List.of(), agent, null, true);
    }

    private static McpCaller serviceFromIdentityProvider(String subject) {
        return new McpCaller(McpCaller.Method.SERVICE, "ws", subject, null, List.of("mcp:read"), "outside-idp",
                subject, null, Map.of(), List.of(), null, null, false);
    }
}
