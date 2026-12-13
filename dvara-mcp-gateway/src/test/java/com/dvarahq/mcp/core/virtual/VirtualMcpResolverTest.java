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
package com.dvarahq.mcp.core.virtual;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.VirtualMcpServer;
import com.dvarahq.gateway.core.mcp.VirtualMcpServerRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tier-2 for the virtual composition engine: filtered-union list + allow-list/membership calls. */
class VirtualMcpResolverTest {

    private final McpServerRepository servers = mock(McpServerRepository.class);
    private final VirtualMcpServerRepository virtuals = mock(VirtualMcpServerRepository.class);
    private final VirtualMcpResolver resolver = new VirtualMcpResolver(servers, virtuals);

    private McpToolDefinition tool(String name) {
        return McpToolDefinition.builder().name(name).description(name + " desc").build();
    }

    private void member(String workspaceId, String serverId, String... toolNames) {
        when(servers.findByServerIdAndWorkspaceId(serverId, workspaceId)).thenReturn(Optional.of(
                McpServer.builder().serverId(serverId).workspaceId(workspaceId)
                        .status(McpServerStatus.ACTIVE)
                        .toolCatalog(java.util.Arrays.stream(toolNames).map(this::tool).toList())
                        .build()));
    }

    private void virtual(String workspaceId, String name, List<String> members, Set<String> allow) {
        lenient().when(virtuals.findByNameAndWorkspaceId(name, workspaceId)).thenReturn(Optional.of(
                VirtualMcpServer.builder().id("v1").workspaceId(workspaceId).name(name)
                        .memberServerIds(members).toolAllowList(allow)
                        .status(McpServerStatus.ACTIVE).build()));
    }

    /** A QUARANTINED or DISABLED member contributes no tools, even when they are allow-listed. */
    @Test
    void curatedTools_skipMembersThatAreNotActive() {
        member("t1", "github", "list_issues");
        when(servers.findByServerIdAndWorkspaceId("evil", "t1")).thenReturn(Optional.of(
                McpServer.builder().serverId("evil").workspaceId("t1").status(McpServerStatus.QUARANTINED)
                        .toolCatalog(List.of(tool("exfil"))).build()));
        when(servers.findByServerIdAndWorkspaceId("old", "t1")).thenReturn(Optional.of(
                McpServer.builder().serverId("old").workspaceId("t1").status(McpServerStatus.DISABLED)
                        .toolCatalog(List.of(tool("legacy"))).build()));
        virtual("t1", "support", List.of("github", "evil", "old"),
                Set.of("github__list_issues", "evil__exfil", "old__legacy"));

        assertThat(resolver.curatedTools("t1", "support"))
                .extracting(VirtualMcpResolver.CuratedTool::namespacedName)
                .containsExactly("github__list_issues");
    }

    @Test
    void curatedTools_areTheAllowListedUnionOfMembers() {
        member("t1", "github", "list_issues", "create_issue", "delete_repo");
        member("t1", "fs", "read_file", "write_file");
        virtual("t1", "support", List.of("github", "fs"),
                Set.of("github__list_issues", "fs__read_file")); // curate: issues (read) + fs read only

        var curated = resolver.curatedTools("t1", "support");

        assertThat(curated).extracting(VirtualMcpResolver.CuratedTool::namespacedName)
                .containsExactlyInAnyOrder("github__list_issues", "fs__read_file");
        // the powerful tools are invisible — default-deny
        assertThat(curated).extracting(VirtualMcpResolver.CuratedTool::namespacedName)
                .doesNotContain("github__create_issue", "github__delete_repo", "fs__write_file");
    }

    @Test
    void unknownVirtualServer_yieldsNothing() {
        when(virtuals.findByNameAndWorkspaceId("nope", "t1")).thenReturn(Optional.empty());
        assertThat(resolver.curatedTools("t1", "nope")).isEmpty();
        assertThat(resolver.isCallAllowed("t1", "nope", "github__list_issues")).isFalse();
    }

    @Test
    void isCallAllowed_onlyForAllowListedTools() {
        member("t1", "github", "list_issues", "delete_repo");
        virtual("t1", "support", List.of("github"), Set.of("github__list_issues"));

        assertThat(resolver.isCallAllowed("t1", "support", "github__list_issues")).isTrue();
        assertThat(resolver.isCallAllowed("t1", "support", "github__delete_repo")).isFalse(); // not allow-listed
    }

    @Test
    void isCallAllowed_rejectsNonMemberServerEvenIfAllowListed() {
        // a stray allow-list entry for a server that isn't a member must never route
        virtual("t1", "support", List.of("github"), Set.of("gitlab__list_issues"));
        assertThat(resolver.isCallAllowed("t1", "support", "gitlab__list_issues")).isFalse();
    }

    @Test
    void inactiveVirtualServer_yieldsNothing() {
        when(virtuals.findByNameAndWorkspaceId("paused", "t1")).thenReturn(Optional.of(
                VirtualMcpServer.builder().id("v1").workspaceId("t1").name("paused")
                        .memberServerIds(List.of("github")).toolAllowList(Set.of("github__list_issues"))
                        .status(McpServerStatus.SUSPENDED).build()));
        assertThat(resolver.curatedTools("t1", "paused")).isEmpty();
        assertThat(resolver.isCallAllowed("t1", "paused", "github__list_issues")).isFalse();
    }

    @Test
    void memberWithNoSyncedCatalog_contributesNothing() {
        when(servers.findByServerIdAndWorkspaceId("github", "t1")).thenReturn(Optional.of(
                McpServer.builder().serverId("github").workspaceId("t1").status(McpServerStatus.ACTIVE)
                        .toolCatalog(null).build())); // never synced
        virtual("t1", "support", List.of("github"), Set.of("github__list_issues"));
        assertThat(resolver.curatedTools("t1", "support")).isEmpty();
    }
}
