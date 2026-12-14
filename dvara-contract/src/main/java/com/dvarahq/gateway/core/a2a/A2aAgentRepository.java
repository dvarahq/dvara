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
package com.dvarahq.gateway.core.a2a;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Persistence contract for the A2A agent registry. Mirrors {@code McpServerRepository}.
 * Every workspace-scoped read filters by {@code workspace_id} (no RLS — explicit at the call site).
 * Implementation: {@code JdbcA2aAgentRepository} (in the licensed persistence module).
 */
public interface A2aAgentRepository {

    Optional<A2aAgent> findById(String id);

    List<A2aAgent> findAll();

    List<A2aAgent> findByWorkspaceId(String workspaceId);

    Optional<A2aAgent> findByAgentIdAndWorkspaceId(String agentId, String workspaceId);

    /**
     * The agent whose {@link A2aAgent#getWorkloadIdentity() workload identity} (a SPIFFE ID or WIMSE URI) is
     * exactly {@code workloadIdentity} in the workspace: how a delegation block's {@code iss} in that form chooses the
     * agent row (design § 7.1). Exact, case-sensitive match; the column is unique within a workspace.
     */
    default Optional<A2aAgent> findByWorkloadIdentityAndWorkspaceId(String workloadIdentity, String workspaceId) {
        if (workloadIdentity == null || workspaceId == null) {
            return Optional.empty();
        }
        return findByWorkspaceId(workspaceId).stream()
                .filter(a -> workloadIdentity.equals(a.getWorkloadIdentity()))
                .findFirst();
    }

    A2aAgent save(A2aAgent agent);

    /**
     * Records a refreshed Agent Card: the card, when it was fetched and its trust state, and nothing else.
     *
     * <p>Discovery called {@link #save}, a full upsert, after a fetch that can take the whole fetch timeout, so an
     * admin change made meanwhile (a suspension, a new endpoint, credential reference or pinned key) was put back.
     * The default loads and saves, for in-memory implementations only; the JDBC repository updates three columns.
     */
    default void updateCard(String id, Map<String, Object> card, Instant fetchedAt, A2aCardTrustState trustState) {
        findById(id).ifPresent(agent -> {
            agent.setAgentCard(card);
            agent.setCardFetchedAt(fetchedAt);
            agent.setCardTrustState(trustState);
            save(agent);
        });
    }

    /**
     * Record how the agent's auth disagrees with the peer's card (null: it does not), without touching
     * any other column, for the same reason as {@link #updateCard}. The default loads and saves, for in-memory
     * implementations only.
     */
    default void updateAuthSchemeFinding(String id, String finding) {
        findById(id).ifPresent(agent -> {
            agent.setAuthSchemeFinding(finding);
            save(agent);
        });
    }

    /**
     * Record the last reachability check, without touching any other column, for the reason
     * {@link #updateCard} gives. {@link #save} never writes it. The default loads and saves, for in-memory
     * implementations only.
     */
    default void recordReachability(String id, A2aReachability reachability) {
        findById(id).ifPresent(agent -> {
            agent.setReachability(reachability);
            save(agent);
        });
    }

    boolean deleteById(String id);

    /** One page (newest first), optionally scoped to a workspace (null/blank = all). */
    default List<A2aAgent> findPage(String workspaceId, int limit, int offset) {
        return findPage(workspaceId, null, null, limit, offset);
    }

    /** Total matching the same workspace scope as {@link #findPage}. */
    default long countMatching(String workspaceId) {
        return countMatching(workspaceId, null, null);
    }

    /**
     * One page (newest first) filtered by workspace (null/blank = all), agent-id substring
     * ({@code name}, case-insensitive; null/blank = any) and status (null/blank = any).
     */
    default List<A2aAgent> findPage(String workspaceId, String name, String status, int limit, int offset) {
        return findPage(workspaceId, name, status, null, limit, offset);
    }

    /** Total matching the same filters as {@link #findPage(String, String, String, int, int)}. */
    default long countMatching(String workspaceId, String name, String status) {
        return countMatching(workspaceId, name, status, null);
    }

    /**
     * As {@link #findPage(String, String, String, int, int)}, also filtered by owner: a case-insensitive
     * substring of {@link A2aAgent#getOwner()}. Null or blank = any owner, including none.
     */
    default List<A2aAgent> findPage(String workspaceId, String name, String status, String owner,
                                    int limit, int offset) {
        return findPage(workspaceId, name, status, owner, null, limit, offset);
    }

    /** Total matching the same filters as {@link #findPage(String, String, String, String, int, int)}. */
    default long countMatching(String workspaceId, String name, String status, String owner) {
        return countMatching(workspaceId, name, status, owner, null);
    }

    /**
     * As {@link #findPage(String, String, String, String, int, int)}, also filtered by tag: an agent
     * carrying that tag, compared without regard to case. Null or blank = any tags, including none.
     */
    default List<A2aAgent> findPage(String workspaceId, String name, String status, String owner, String tag,
                                    int limit, int offset) {
        List<A2aAgent> m = matching(workspaceId, name, status, owner, tag);
        int s = Math.min(Math.max(0, offset), m.size());
        int e = Math.min(s + Math.max(0, limit), m.size());
        return m.subList(s, e);
    }

    /** Total matching the same filters as {@link #findPage(String, String, String, String, String, int, int)}. */
    default long countMatching(String workspaceId, String name, String status, String owner, String tag) {
        return matching(workspaceId, name, status, owner, tag).size();
    }

    /** Whether {@code tags} holds {@code tag}, ignoring case. A blank tag matches every list. */
    static boolean hasTag(List<String> tags, String tag) {
        if (tag == null || tag.isBlank()) {
            return true;
        }
        return tags != null && tags.stream().anyMatch(t -> t != null && t.trim().equalsIgnoreCase(tag.trim()));
    }

    private List<A2aAgent> matching(String workspaceId, String name, String status, String owner, String tag) {
        List<A2aAgent> base = workspaceId != null && !workspaceId.isBlank() ? findByWorkspaceId(workspaceId) : findAll();
        String n = name == null ? null : name.trim().toLowerCase();
        String st = status == null || status.isBlank() ? null : status.trim();
        return base.stream()
                .filter(a -> n == null || n.isEmpty()
                        || (a.getAgentId() != null && a.getAgentId().toLowerCase().contains(n)))
                .filter(a -> st == null
                        || (a.getStatus() != null && a.getStatus().name().equalsIgnoreCase(st)))
                .filter(a -> com.dvarahq.gateway.core.registry.RegistryOwner.matches(a.getOwner(), owner))
                .filter(a -> hasTag(a.getTags(), tag))
                .toList();
    }
}
