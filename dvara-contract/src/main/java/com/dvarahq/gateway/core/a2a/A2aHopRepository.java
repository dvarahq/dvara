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
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Persistence for the A2A per-hop metering rows. Every read filters {@code workspace_id}
 * (no RLS). Implementation: {@code JdbcA2aHopRepository} (the licensed persistence module).
 */
public interface A2aHopRepository {

    void save(A2aHopRecord record);

    /**
     * Persist a whole batch of hops atomically (telemetry ingest). The default persists one at
     * a time for lightweight stubs; the JDBC repository overrides it with a single multi-row insert.
     * <b>The batch path is idempotent on {@code id}</b> ({@code ON CONFLICT DO NOTHING}) even though
     * the single-row {@link #save} is a plain insert — the drain shipper retries, so a redelivered
     * hop must not become a duplicate row.
     */
    default void saveAll(List<A2aHopRecord> records) {
        records.forEach(this::save);
    }

    List<A2aHopRecord> findAll();

    /**
     * The hops that sent one stored credential to a peer agent, oldest first, at most {@code limit}. The A2A
     * half of the LLM and MCP by-credential lookups: an investigation asks "when did this start", so the first use is
     * the top row. Hops with no fingerprint (delegated, or no credential sent) never match.
     */
    default List<A2aHopRecord> findByCredentialFingerprint(String fingerprint, Instant from, Instant to, int limit) {
        throw new UnsupportedOperationException(
                getClass().getSimpleName() + " does not support credential-fingerprint lookup");
    }

    /**
     * Hops per value of one tag, for the cost-by-tag report: the hops {@link #countHops} counts (a hop refused
     * before it reached the peer is left out), grouped by the row's {@code tags} value for {@code tagKey}. A null
     * workspace is install-wide; a null bound is open. The default reads no tags and reports none.
     */
    default java.util.Map<String, Long> countHopsByTag(String tagKey, String workspaceId, java.time.Instant from,
                                                      java.time.Instant to) {
        return java.util.Map.of();
    }

    /**
     * Hops this workspace made in a window — the A2A unit of the per-workspace quota. A hop refused before it reached
     * the peer ({@link A2aHopRecord#isRefusedBeforePeer()}) is not counted.
     *
     * <p>The A2A sibling of {@code McpToolCallRepository.countCalls}. Default is an in-memory count
     * so an install without a JDBC store still enforces; {@code JdbcA2aHopRepository} overrides with
     * {@code COUNT(*)} so the hot path is one aggregate rather than a full table read into heap.
     *
     * <p><b>Counted at the store, not per pod</b>, which is what makes the cap fleet-wide. A
     * per-pod counter would let a workspace multiply its allowance by the number of replicas it happens
     * to land on — an allowance that grows as we scale is not a cap.
     */
    default long countHops(String workspaceId, java.time.Instant from, java.time.Instant to) {
        // a null workspace means INSTALL-WIDE, matching countCalls on the MCP side. The
        // JDBC override omits the predicate entirely; this default must agree, or a non-JDBC
        // implementation reports zero for a whole fleet and the usage report looks healthy while
        // billing nothing.
        List<A2aHopRecord> rows = workspaceId == null ? findAll() : findByWorkspaceId(workspaceId);
        return rows.stream()
                .filter(r -> r.getTimestamp() != null
                        && !r.getTimestamp().isBefore(from)
                        && r.getTimestamp().isBefore(to))
                .filter(r -> !r.isRefusedBeforePeer())   // A refused hop is not counted
                .count();
    }

    /**
     * The Console analytics figures for one workspace or ({@code null}) the whole install, with the skills
     * and the agent leaderboard cut to the sizes asked for.
     *
     * <p>The analytics page and both of its fragments read every hop with {@link #findAll()} and counted them in
     * the control plane's heap on every refresh. The default still counts in memory, for implementations without a
     * store; the JDBC repository overrides it with SQL aggregates. Blank text counts as absent in both.</p>
     */
    default A2aHopAnalytics analytics(String workspaceId, int topSkillsLimit, int leaderboardLimit) {
        List<A2aHopRecord> hops = workspaceId == null ? findAll() : findByWorkspaceId(workspaceId);
        long errors = 0, delegated = 0, pii = 0;
        var conversations = new java.util.HashSet<String>();
        var sessions = new java.util.HashSet<String>();
        var agents = new java.util.HashSet<String>();
        var policy = new java.util.LinkedHashMap<String, Long>();
        var errorCodes = new java.util.LinkedHashMap<String, Long>();
        var authModes = new java.util.LinkedHashMap<String, Long>();
        var skills = new java.util.LinkedHashMap<String, Long>();
        var perAgent = new java.util.LinkedHashMap<String, long[]>();   // agent -> [hops, errors]
        for (A2aHopRecord h : hops) {
            if (h.isError()) errors++;
            if ("DELEGATED".equals(h.getAuthMode())) delegated++;
            if (h.isPiiInRequest() || h.isPiiInResponse()) pii++;
            if (present(h.getContextId())) conversations.add(h.getContextId());
            if (present(h.getSessionId())) sessions.add(h.getSessionId());
            policy.merge(present(h.getPolicyDecision()) ? h.getPolicyDecision() : "UNSET", 1L, Long::sum);
            if (h.isError()) errorCodes.merge(present(h.getErrorCode()) ? h.getErrorCode() : "UNKNOWN", 1L, Long::sum);
            authModes.merge(present(h.getAuthMode()) ? h.getAuthMode() : "STORED", 1L, Long::sum);
            if (present(h.getSkill())) skills.merge(h.getSkill(), 1L, Long::sum);
            for (String agent : new String[] {h.getSourceAgentId(), h.getTargetAgentId()}) {
                if (!present(agent)) continue;
                agents.add(agent);
                long[] c = perAgent.computeIfAbsent(agent, k -> new long[2]);
                c[0]++;
                if (h.isError()) c[1]++;
            }
        }
        List<A2aHopAnalytics.AgentHops> leaderboard = perAgent.entrySet().stream()
                .map(e -> new A2aHopAnalytics.AgentHops(e.getKey(), e.getValue()[0], e.getValue()[1]))
                // Ties by name, as the SQL orders them: with a limit, a tie at the cut-off must show the same
                // agents whichever implementation answers.
                .sorted(Comparator.comparingLong(A2aHopAnalytics.AgentHops::hopCount).reversed()
                        .thenComparing(A2aHopAnalytics.AgentHops::agentId))
                .limit(Math.max(0, leaderboardLimit))
                .toList();
        return new A2aHopAnalytics(hops.size(), errors, delegated, pii, conversations.size(), sessions.size(),
                agents.size(), mostFrequentFirst(policy, Integer.MAX_VALUE), mostFrequentFirst(errorCodes, Integer.MAX_VALUE),
                mostFrequentFirst(authModes, Integer.MAX_VALUE), mostFrequentFirst(skills, topSkillsLimit), leaderboard);
    }

    private static boolean present(String s) {
        return s != null && !s.isBlank();
    }

    private static java.util.Map<String, Long> mostFrequentFirst(java.util.Map<String, Long> counts, int limit) {
        return counts.entrySet().stream()
                .sorted(java.util.Map.Entry.<String, Long>comparingByValue().reversed()
                        .thenComparing(java.util.Map.Entry.comparingByKey()))   // ties by name, as the SQL
                .limit(Math.max(0, limit))
                .collect(java.util.LinkedHashMap::new, (m, e) -> m.put(e.getKey(), e.getValue()), java.util.Map::putAll);
    }

    List<A2aHopRecord> findByWorkspaceId(String workspaceId);

    /** Every workspace's hops under this session id. The id is the client's choice, so it can span workspaces. */
    List<A2aHopRecord> findBySessionId(String sessionId);

    /**
     * One workspace's hops under this session id, newest first. A session is a workspace and a session id
     * together: two workspaces can use the same id, and a session page must not mix their hops.
     */
    default List<A2aHopRecord> findBySessionId(String workspaceId, String sessionId) {
        return findBySessionId(sessionId).stream()
                .filter(r -> java.util.Objects.equals(workspaceId, r.getWorkspaceId()))
                .toList();
    }

    /** All hops in an A2A conversation ({@code context_id}), newest first. */
    default List<A2aHopRecord> findByContextId(String contextId) {
        return findAll().stream()
                .filter(r -> contextId != null && contextId.equals(r.getContextId()))
                .sorted(Comparator.comparing(A2aHopRecord::getTimestamp,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    /**
     * One workspace's hops in an A2A conversation. Context ids come from peers and are not
     * globally unique, so every workspace-facing investigation and export must use this shape.
     */
    default List<A2aHopRecord> findByContextId(String workspaceId, String contextId) {
        return findByContextId(contextId).stream()
                .filter(r -> java.util.Objects.equals(workspaceId, r.getWorkspaceId()))
                .toList();
    }

    /** A single hop by id — an indexed point lookup for the control plane detail view. */
    default Optional<A2aHopRecord> findById(String id) {
        return findAll().stream().filter(r -> id != null && id.equals(r.getId())).findFirst();
    }

    /**
     * Keyset (seek) page — O(limit) at any depth, the A2A analogue of
     * {@code McpToolCallRepository.findKeyset}. Filters ({@code workspaceId} exact,
     * {@code agent} substring against source OR target, {@code skill} substring) are each a
     * wildcard when {@code null} and AND-combine. FETCH order: DESC when {@code older}
     * (tail + "Older" walk), ASC when not ("Newer"); the control plane {@code KeysetPager} trims
     * the probe row and reverses the ASC case. JDBC overrides with a {@code (timestamp, id)}
     * row-comparison seek.
     */
    default List<A2aHopRecord> findKeyset(String workspaceId, String agent, String skill,
                                          Instant cursorTs, String cursorId, boolean older, int limit) {
        return findKeyset(workspaceId, agent, skill, false, cursorTs, cursorId, older, limit);
    }

    /**
     * {@link #findKeyset(String, String, String, Instant, String, boolean, int)} with one more filter: when
     * {@code wouldRefuseOnly}, only the hops the delegation guard let through in observe mode that enforce would have
     * refused.
     */
    default List<A2aHopRecord> findKeyset(String workspaceId, String agent, String skill, boolean wouldRefuseOnly,
                                          Instant cursorTs, String cursorId, boolean older, int limit) {
        var byKey = Comparator
                .comparing(A2aHopRecord::getTimestamp, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(A2aHopRecord::getId, Comparator.nullsLast(Comparator.naturalOrder()));
        return matching(workspaceId, agent, skill, wouldRefuseOnly).stream()
                .filter(r -> cursorTs == null
                        || (older ? seekLess(r, cursorTs, cursorId) : seekGreater(r, cursorTs, cursorId)))
                .sorted(older ? byKey.reversed() : byKey)
                .limit(Math.max(1, limit))
                .toList();
    }

    /** Total hops matching the same filters as {@link #findKeyset} (for tests / summaries). */
    default long countMatching(String workspaceId, String agent, String skill) {
        return countMatching(workspaceId, agent, skill, false);
    }

    /** Total hops matching the same filters as {@link #findKeyset(String, String, String, boolean, Instant, String, boolean, int)}. */
    default long countMatching(String workspaceId, String agent, String skill, boolean wouldRefuseOnly) {
        return matching(workspaceId, agent, skill, wouldRefuseOnly).size();
    }

    private static boolean seekLess(A2aHopRecord r, Instant ts, String id) {
        int c = r.getTimestamp().compareTo(ts);
        return c < 0 || (c == 0 && r.getId().compareTo(id) < 0);
    }

    private static boolean seekGreater(A2aHopRecord r, Instant ts, String id) {
        int c = r.getTimestamp().compareTo(ts);
        return c > 0 || (c == 0 && r.getId().compareTo(id) > 0);
    }

    /**
     * A derived page of A2A sessions (newest activity first) — {@code a2a_hops} grouped by
     * {@code session_id}, scoped to a workspace (null/blank = all) and an optional session-id
     * substring. Null session ids are excluded. Default is an in-memory group; JDBC overrides
     * with SQL {@code GROUP BY}. Mirrors {@code McpSessionTracker.findPage}.
     */
    default List<A2aSessionSummary> findSessionsPage(String workspaceId, String sessionIdLike,
                                                     int limit, int offset) {
        List<A2aSessionSummary> all = sessions(workspaceId, sessionIdLike);
        int s = Math.min(Math.max(0, offset), all.size());
        int e = Math.min(s + Math.max(0, limit), all.size());
        return all.subList(s, e);
    }

    /** Total distinct sessions matching the same filters as {@link #findSessionsPage}. */
    default long countSessions(String workspaceId, String sessionIdLike) {
        return sessions(workspaceId, sessionIdLike).size();
    }

    private List<A2aSessionSummary> sessions(String workspaceId, String sessionIdLike) {
        String sid = sessionIdLike == null || sessionIdLike.isBlank() ? null : sessionIdLike.trim().toLowerCase();
        var bySession = new java.util.LinkedHashMap<String, java.util.List<A2aHopRecord>>();
        findAll().stream()
                .filter(r -> r.getSessionId() != null && !r.getSessionId().isBlank())
                .filter(r -> workspaceId == null || workspaceId.equals(r.getWorkspaceId()))
                .filter(r -> sid == null || r.getSessionId().toLowerCase().contains(sid))
                .forEach(r -> bySession.computeIfAbsent(r.getSessionId(), k -> new java.util.ArrayList<>()).add(r));
        return bySession.values().stream()
                .map(A2aHopRepository::summarize)
                .sorted(Comparator.comparing(A2aSessionSummary::lastSeen,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    /**
     * A derived page of A2A conversations (newest activity first) — {@code a2a_hops} grouped by
     * {@code context_id}, scoped to a workspace (null/blank = all) and an optional context-id
     * substring. Null context ids are excluded. Default is an in-memory group; JDBC overrides
     * with SQL {@code GROUP BY}. The protocol-native analogue of {@link #findSessionsPage}.
     */
    default List<A2aConversationSummary> findConversationsPage(String workspaceId, String contextIdLike,
                                                              int limit, int offset) {
        List<A2aConversationSummary> all = conversations(workspaceId, contextIdLike);
        int s = Math.min(Math.max(0, offset), all.size());
        int e = Math.min(s + Math.max(0, limit), all.size());
        return all.subList(s, e);
    }

    /** Total distinct conversations matching the same filters as {@link #findConversationsPage}. */
    default long countConversations(String workspaceId, String contextIdLike) {
        return conversations(workspaceId, contextIdLike).size();
    }

    private List<A2aConversationSummary> conversations(String workspaceId, String contextIdLike) {
        String cid = contextIdLike == null || contextIdLike.isBlank() ? null : contextIdLike.trim().toLowerCase();
        var byContext = new java.util.LinkedHashMap<String, java.util.List<A2aHopRecord>>();
        findAll().stream()
                .filter(r -> r.getContextId() != null && !r.getContextId().isBlank())
                .filter(r -> workspaceId == null || workspaceId.equals(r.getWorkspaceId()))
                .filter(r -> cid == null || r.getContextId().toLowerCase().contains(cid))
                .forEach(r -> byContext.computeIfAbsent(r.getContextId(), k -> new java.util.ArrayList<>()).add(r));
        return byContext.values().stream()
                .map(hops -> {
                    A2aSessionSummary g = summarize(hops);   // reuse the aggregate math
                    return new A2aConversationSummary(hops.get(0).getContextId(), g.workspaceId(),
                            g.hopCount(), g.errorCount(), g.totalLatencyMs(), g.distinctSkills(),
                            g.firstSeen(), g.lastSeen());
                })
                .sorted(Comparator.comparing(A2aConversationSummary::lastSeen,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    private static A2aSessionSummary summarize(List<A2aHopRecord> hops) {
        A2aHopRecord any = hops.get(0);
        long errors = hops.stream().filter(A2aHopRecord::isError).count();
        long latency = hops.stream().mapToLong(A2aHopRecord::getLatencyMs).sum();
        long skills = hops.stream().map(A2aHopRecord::getSkill)
                .filter(java.util.Objects::nonNull).distinct().count();
        Instant first = hops.stream().map(A2aHopRecord::getTimestamp)
                .filter(java.util.Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
        Instant last = hops.stream().map(A2aHopRecord::getTimestamp)
                .filter(java.util.Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
        return new A2aSessionSummary(any.getSessionId(), any.getWorkspaceId(), hops.size(),
                errors, latency, skills, first, last);
    }

    private List<A2aHopRecord> matching(String workspaceId, String agent, String skill, boolean wouldRefuseOnly) {
        String ag = agent == null || agent.isBlank() ? null : agent.trim().toLowerCase();
        String sk = skill == null || skill.isBlank() ? null : skill.trim().toLowerCase();
        return findAll().stream()
                .filter(r -> workspaceId == null || workspaceId.equals(r.getWorkspaceId()))
                .filter(r -> ag == null
                        || (r.getSourceAgentId() != null && r.getSourceAgentId().toLowerCase().contains(ag))
                        || (r.getTargetAgentId() != null && r.getTargetAgentId().toLowerCase().contains(ag)))
                .filter(r -> sk == null || (r.getSkill() != null && r.getSkill().toLowerCase().contains(sk)))
                .filter(r -> !wouldRefuseOnly || r.getDelegationWouldRefuse() != null)
                .sorted(Comparator.comparing(A2aHopRecord::getTimestamp,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }
}
