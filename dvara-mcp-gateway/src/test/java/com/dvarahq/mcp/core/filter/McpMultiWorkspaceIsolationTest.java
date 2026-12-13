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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.gateway.core.mcp.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests verifying multi-workspace isolation across MCP gateway components.
 * Uses in-memory implementations to verify workspace scoping guarantees.
 */
class McpMultiWorkspaceIsolationTest {

    private InMemoryMcpServerRepo serverRepo;
    private InMemoryMcpToolCallRepo toolCallRepo;
    private InMemorySessionTracker sessionTracker;

    @BeforeEach
    void setUp() {
        serverRepo = new InMemoryMcpServerRepo();
        toolCallRepo = new InMemoryMcpToolCallRepo();
        sessionTracker = new InMemorySessionTracker();
    }

    @Test
    void workspaceA_cannotSeeWorkspaceB_servers() {
        McpServer serverA = McpServer.builder()
                .id("id-a").serverId("shared-name").workspaceId("workspace-a")
                .status(McpServerStatus.ACTIVE).build();
        McpServer serverB = McpServer.builder()
                .id("id-b").serverId("shared-name").workspaceId("workspace-b")
                .status(McpServerStatus.ACTIVE).build();

        serverRepo.save(serverA);
        serverRepo.save(serverB);

        List<McpServer> workspaceAServers = serverRepo.findByWorkspaceId("workspace-a");
        List<McpServer> workspaceBServers = serverRepo.findByWorkspaceId("workspace-b");

        assertThat(workspaceAServers).hasSize(1).allMatch(s -> s.getWorkspaceId().equals("workspace-a"));
        assertThat(workspaceBServers).hasSize(1).allMatch(s -> s.getWorkspaceId().equals("workspace-b"));
    }

    @Test
    void sameServerId_differentWorkspaces_areIndependent() {
        McpServer serverA = McpServer.builder()
                .id("id-a").serverId("calculator").workspaceId("workspace-a")
                .url("http://calc-a").status(McpServerStatus.ACTIVE).build();
        McpServer serverB = McpServer.builder()
                .id("id-b").serverId("calculator").workspaceId("workspace-b")
                .url("http://calc-b").status(McpServerStatus.ACTIVE).build();

        serverRepo.save(serverA);
        serverRepo.save(serverB);

        Optional<McpServer> resolvedA = serverRepo.findByServerIdAndWorkspaceId("calculator", "workspace-a");
        Optional<McpServer> resolvedB = serverRepo.findByServerIdAndWorkspaceId("calculator", "workspace-b");

        assertThat(resolvedA).isPresent();
        assertThat(resolvedB).isPresent();
        assertThat(resolvedA.get().getUrl()).isEqualTo("http://calc-a");
        assertThat(resolvedB.get().getUrl()).isEqualTo("http://calc-b");
    }

    @Test
    void toolCallRepo_isolatesByWorkspace() {
        McpToolCallRecord recordA = McpToolCallRecord.builder()
                .id("r1").workspaceId("workspace-a").serverId("s1").toolName("search")
                .sessionId("sess-a").timestamp(Instant.now()).build();
        McpToolCallRecord recordB = McpToolCallRecord.builder()
                .id("r2").workspaceId("workspace-b").serverId("s1").toolName("search")
                .sessionId("sess-b").timestamp(Instant.now()).build();

        toolCallRepo.save(recordA);
        toolCallRepo.save(recordB);

        assertThat(toolCallRepo.findByWorkspaceId("workspace-a")).hasSize(1)
                .allMatch(r -> r.getWorkspaceId().equals("workspace-a"));
        assertThat(toolCallRepo.findByWorkspaceId("workspace-b")).hasSize(1)
                .allMatch(r -> r.getWorkspaceId().equals("workspace-b"));
    }

    @Test
    void sessionTracker_isolatesByWorkspace() {
        McpRequest reqA = McpRequest.builder()
                .workspaceId("workspace-a").sessionId("sess-a").serverId("s1").toolName("t1").build();
        McpRequest reqB = McpRequest.builder()
                .workspaceId("workspace-b").sessionId("sess-b").serverId("s2").toolName("t2").build();
        McpResponse resp = McpResponse.builder().httpStatus(200).latencyMs(10).build();

        sessionTracker.recordCall(reqA, resp);
        sessionTracker.recordCall(reqB, resp);

        List<McpSession> sessionsA = sessionTracker.getSessionsByWorkspaceId("workspace-a");
        List<McpSession> sessionsB = sessionTracker.getSessionsByWorkspaceId("workspace-b");

        assertThat(sessionsA).hasSize(1).allMatch(s -> s.getWorkspaceId().equals("workspace-a"));
        assertThat(sessionsB).hasSize(1).allMatch(s -> s.getWorkspaceId().equals("workspace-b"));
    }

    @Test
    void workspaceContextFilter_rejectsWithoutWorkspace() {
        McpWorkspaceContextFilter filter = new McpWorkspaceContextFilter(org.mockito.Mockito.mock(com.dvarahq.core.workspace.WorkspaceRepository.class));
        McpRequest request = McpRequest.builder().serverId("s1").build();
        McpFilterChain chain = req -> McpResponse.builder().httpStatus(200).build();

        McpResponse response = filter.filter(request, chain);
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("mcp_workspace_required");
    }

    @Test
    void sharedServer_pattern_worksViaWorkspaceId() {
        // A shared server (workspaceId=null) can be created, but workspace queries don't see it
        McpServer shared = McpServer.builder()
                .id("id-shared").serverId("global-calc").workspaceId(null)
                .status(McpServerStatus.ACTIVE).build();
        McpServer workspaceSpecific = McpServer.builder()
                .id("id-t1").serverId("workspace-calc").workspaceId("workspace-1")
                .status(McpServerStatus.ACTIVE).build();

        serverRepo.save(shared);
        serverRepo.save(workspaceSpecific);

        // Workspace-scoped query returns only workspace-specific
        assertThat(serverRepo.findByWorkspaceId("workspace-1")).hasSize(1);
        // findAll returns all
        assertThat(serverRepo.findAll()).hasSize(2);
    }

    // === In-memory test implementations ===

    static class InMemoryMcpServerRepo implements McpServerRepository {
        private final ConcurrentHashMap<String, McpServer> store = new ConcurrentHashMap<>();

        @Override
        public Optional<McpServer> findById(String id) {
            return Optional.ofNullable(store.get(id));
        }

        @Override
        public List<McpServer> findAll() {
            return List.copyOf(store.values());
        }

        @Override
        public List<McpServer> findByWorkspaceId(String workspaceId) {
            return store.values().stream()
                    .filter(s -> workspaceId.equals(s.getWorkspaceId()))
                    .toList();
        }

        @Override
        public Optional<McpServer> findByServerIdAndWorkspaceId(String serverId, String workspaceId) {
            return store.values().stream()
                    .filter(s -> serverId.equals(s.getServerId()) && workspaceId.equals(s.getWorkspaceId()))
                    .findFirst();
        }

        @Override
        public McpServer save(McpServer server) {
            store.put(server.getId(), server);
            return server;
        }

        @Override
        public boolean deleteById(String id) {
            return store.remove(id) != null;
        }
    }

    static class InMemoryMcpToolCallRepo implements McpToolCallRepository {
        private final CopyOnWriteArrayList<McpToolCallRecord> records = new CopyOnWriteArrayList<>();

        @Override
        public void save(McpToolCallRecord record) {
            records.add(record);
        }

        @Override
        public List<McpToolCallRecord> findAll() {
            return List.copyOf(records);
        }

        @Override
        public List<McpToolCallRecord> findByWorkspaceId(String workspaceId) {
            return records.stream().filter(r -> workspaceId.equals(r.getWorkspaceId())).toList();
        }

        @Override
        public List<McpToolCallRecord> findBySessionId(String workspaceId, String sessionId) {
            return records.stream().filter(r -> sessionId.equals(r.getSessionId())
                    && java.util.Objects.equals(workspaceId, r.getWorkspaceId())).toList();
        }

        @Override
        public List<McpToolCallRecord> findByServerId(String serverId) {
            return records.stream().filter(r -> serverId.equals(r.getServerId())).toList();
        }

        @Override
        public List<McpToolCallRecord> findByToolName(String toolName) {
            return records.stream().filter(r -> toolName.equals(r.getToolName())).toList();
        }

        @Override
        public List<McpToolCallRecord> findByTimestampBetween(Instant from, Instant to) {
            return records.stream()
                    .filter(r -> !r.getTimestamp().isBefore(from) && !r.getTimestamp().isAfter(to))
                    .toList();
        }

        @Override
        public long count() {
            return records.size();
        }
    }

    static class InMemorySessionTracker implements McpSessionTracker {
        private final ConcurrentHashMap<String, McpSession> sessions = new ConcurrentHashMap<>();

        @Override
        public void recordCall(McpRequest request, McpResponse response) {
            sessions.compute(request.getSessionId(), (id, existing) -> {
                if (existing == null) {
                    return McpSession.builder()
                            .sessionId(request.getSessionId())
                            .workspaceId(request.getWorkspaceId())
                            .firstSeen(Instant.now())
                            .lastSeen(Instant.now())
                            .toolCallCount(1)
                            .active(true)
                            .build();
                }
                existing.setToolCallCount(existing.getToolCallCount() + 1);
                existing.setLastSeen(Instant.now());
                return existing;
            });
        }

        @Override
        public Optional<McpSession> getSession(String workspaceId, String sessionId) {
            return Optional.ofNullable(sessions.get(sessionId))
                    .filter(s -> java.util.Objects.equals(workspaceId, s.getWorkspaceId()));
        }

        @Override
        public List<McpSession> getActiveSessions() {
            return sessions.values().stream().filter(McpSession::isActive).toList();
        }

        @Override
        public List<McpSession> getAllSessions() {
            return List.copyOf(sessions.values());
        }

        @Override
        public List<McpSession> getSessionsByWorkspaceId(String workspaceId) {
            return sessions.values().stream()
                    .filter(s -> workspaceId.equals(s.getWorkspaceId()))
                    .toList();
        }

        @Override
        public void killSession(String workspaceId, String sessionId) {
            McpSession session = getSession(workspaceId, sessionId).orElse(null);
            if (session != null) session.setActive(false);
        }

        @Override
        public boolean isKilled(String workspaceId, String sessionId) {
            McpSession session = getSession(workspaceId, sessionId).orElse(null);
            return session != null && !session.isActive();
        }
    }
}
