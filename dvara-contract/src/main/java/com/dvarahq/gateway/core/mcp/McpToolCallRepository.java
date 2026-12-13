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
package com.dvarahq.gateway.core.mcp;

import java.time.Instant;
import java.util.List;

/**
 * Repository for MCP tool call records.
 */
public interface McpToolCallRepository {

    void save(McpToolCallRecord record);

    /**
     * Persist a whole batch of records atomically (telemetry ingest). The default persists
     * one at a time for lightweight stubs; the JDBC repository overrides it with a single multi-row
     * insert, idempotent on the record {@code id} — so a retried drain batch lands each row once.
     */
    default void saveAll(List<McpToolCallRecord> records) {
        records.forEach(this::save);
    }

    List<McpToolCallRecord> findAll();

    List<McpToolCallRecord> findByWorkspaceId(String workspaceId);

    /** One workspace's calls under a session id; the same id can be another workspace's session. */
    List<McpToolCallRecord> findBySessionId(String workspaceId, String sessionId);

    List<McpToolCallRecord> findByServerId(String serverId);

    List<McpToolCallRecord> findByToolName(String toolName);

    List<McpToolCallRecord> findByTimestampBetween(Instant from, Instant to);

    long count();

    /**
     * governed tool calls per value of one tag, for the cost-by-tag report: the calls {@link #countCalls}
     * counts (a policy-denied call reached no server), grouped by the row's {@code tags} value for {@code tagKey}. A
     * null workspace is install-wide; a null bound is open. The default reads no tags and reports none.
     */
    default java.util.Map<String, Long> countCallsByTag(String tagKey, String workspaceId, Instant from, Instant to) {
        return java.util.Map.of();
    }


    /**
     * Counts MCP tool calls for a workspace over {@code [from, to)} — the MCP
     * billing unit for the D1 usage report. {@code workspaceId == null}
     * counts install-wide. A call a policy denied is recorded ({@code policy_decision = DENY}) but never reached its
     * server, so it is not counted. Default filters {@link #findByTimestampBetween};
     * the JDBC repository overrides with a {@code COUNT(*)}.
     */
    default long countCalls(String workspaceId, Instant from, Instant to) {
        return findByTimestampBetween(from, to).stream()
                // Half-open, as the SQL count: findByTimestampBetween includes both ends, and a call stamped exactly
                // at the end of a month must count in that month or the next, not both.
                .filter(r -> r.getTimestamp() != null && r.getTimestamp().isBefore(to))
                .filter(r -> workspaceId == null || workspaceId.equals(r.getWorkspaceId()))
                .filter(r -> !"DENY".equals(r.getPolicyDecision()))   // denied calls reached no server
                .count();
    }

    /**
     * Calls grouped by server and tool, for one workspace or ({@code null}) the whole install.
     *
     * <p>The Console analytics page and its heatmap fragment read every row with {@link #findAll()} and grouped them
     * in the Console's heap on each refresh. The default still groups in memory, for implementations without a
     * store; the JDBC repository overrides it with one {@code GROUP BY}.</p>
     */
    default List<McpToolCallSummary> summarizeByServerAndTool(String workspaceId) {
        List<McpToolCallRecord> rows = workspaceId == null ? findAll() : findByWorkspaceId(workspaceId);
        var groups = new java.util.LinkedHashMap<String, List<McpToolCallRecord>>();
        for (McpToolCallRecord r : rows) {
            groups.computeIfAbsent(r.getServerId() + "::" + r.getToolName(), k -> new java.util.ArrayList<>()).add(r);
        }
        return groups.values().stream()
                .map(g -> new McpToolCallSummary(g.get(0).getServerId(), g.get(0).getToolName(), g.size(),
                        g.stream().filter(McpToolCallRecord::isError).count(),
                        g.stream().mapToLong(McpToolCallRecord::getLatencyMs).average().orElse(0)))
                .sorted(java.util.Comparator.comparing(McpToolCallSummary::serverId, java.util.Comparator.nullsLast(
                                java.util.Comparator.<String>naturalOrder()))
                        .thenComparing(McpToolCallSummary::toolName, java.util.Comparator.nullsLast(
                                java.util.Comparator.<String>naturalOrder())))   // as the SQL orders them
                .toList();
    }

    /**
     * One workspace's tool calls grouped by server and tool, with the first and last call: what the scope
     * report compares with what the workspace was granted. Counts {@code tools/call} rows only, and not a call a
     * policy denied, which never reached its server. The default groups in memory, for implementations
     * without a store; the JDBC repository overrides it with one {@code GROUP BY}.
     */
    default List<McpToolUsage> summarizeToolUsage(String workspaceId) {
        var groups = new java.util.LinkedHashMap<String, List<McpToolCallRecord>>();
        for (McpToolCallRecord r : findByWorkspaceId(workspaceId)) {
            if (!"tools/call".equals(r.getOperation()) || r.getToolName() == null
                    || "DENY".equals(r.getPolicyDecision())) {
                continue;
            }
            groups.computeIfAbsent(r.getServerId() + "::" + r.getToolName(), k -> new java.util.ArrayList<>()).add(r);
        }
        return groups.values().stream()
                .map(g -> new McpToolUsage(g.get(0).getServerId(), g.get(0).getToolName(), g.size(),
                        g.stream().map(McpToolCallRecord::getTimestamp).filter(java.util.Objects::nonNull)
                                .min(java.util.Comparator.naturalOrder()).orElse(null),
                        g.stream().map(McpToolCallRecord::getTimestamp).filter(java.util.Objects::nonNull)
                                .max(java.util.Comparator.naturalOrder()).orElse(null)))
                .sorted(java.util.Comparator.comparing(McpToolUsage::serverId)
                        .thenComparing(McpToolUsage::toolName))   // as the SQL orders them
                .toList();
    }

    /**
     * A bounded, newest-first page of tool calls matching all supplied filters (each
     * {@code null} is a wildcard; filters combine with AND). Pushes limit + offset to
     * the store so the observability page never loads an unbounded result set. Default
     * is an in-memory slice; JDBC overrides with SQL {@code LIMIT/OFFSET}.
     */
    default List<McpToolCallRecord> findPage(String workspaceId, String serverId, String toolName,
                                             int limit, int offset) {
        List<McpToolCallRecord> matched = matching(workspaceId, serverId, toolName);
        int start = Math.min(Math.max(0, offset), matched.size());
        int end = Math.min(start + Math.max(0, limit), matched.size());
        return matched.subList(start, end);
    }

    /** Total tool calls matching the same filters as {@link #findPage} (for the page count). */
    default long countMatching(String workspaceId, String serverId, String toolName) {
        return matching(workspaceId, serverId, toolName).size();
    }

    /**
     * The calls that sent one stored credential upstream, oldest first, at most {@code limit}. The
     * MCP half of the LLM plane's by-credential lookup: an investigation asks "when did this start", so the
     * first use is the top row. Rows with no fingerprint (delegated calls, no credential) never match.
     */
    default List<McpToolCallRecord> findByCredentialFingerprint(String fingerprint, Instant from, Instant to,
                                                               int limit) {
        throw new UnsupportedOperationException(
                getClass().getSimpleName() + " does not support credential-fingerprint lookup");
    }

    /** A single tool-call record by id — an indexed point lookup for the detail view. */
    default java.util.Optional<McpToolCallRecord> findById(String id) {
        return findAll().stream().filter(r -> id != null && id.equals(r.getId())).findFirst();
    }

    /**
     * Keyset (seek) page — O(limit) at any depth, unlike {@link #findPage}'s O(offset).
     * FETCH order: DESC when {@code older} (tail + "Older" walk), ASC when not ("Newer").
     * The Console {@code KeysetPager} trims the probe row and reverses the ASC case.
     * JDBC overrides with a {@code (timestamp, id)} row-comparison seek.
     */
    default List<McpToolCallRecord> findKeyset(String workspaceId, String serverId, String toolName,
                                               Instant cursorTs, String cursorId, boolean older, int limit) {
        var byKey = java.util.Comparator
                .comparing(McpToolCallRecord::getTimestamp, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                .thenComparing(McpToolCallRecord::getId, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
        return matching(workspaceId, serverId, toolName).stream()
                .filter(r -> cursorTs == null
                        || (older ? seekLess(r, cursorTs, cursorId) : seekGreater(r, cursorTs, cursorId)))
                .sorted(older ? byKey.reversed() : byKey)
                .limit(Math.max(1, limit))
                .toList();
    }

    /**
     * {@link #findKeyset(String, String, String, Instant, String, boolean, int)} narrowed to one agent (the
     * call's {@code user_id}: a token's subject, or the API key's name) and one trace id. A null filter is no
     * narrowing. The default filters the full keyset walk in memory; the JDBC repository adds them to its query.
     */
    default List<McpToolCallRecord> findKeyset(String workspaceId, String serverId, String toolName, String userId,
                                               String traceId, Instant cursorTs, String cursorId, boolean older,
                                               int limit) {
        if (userId == null && traceId == null) {
            return findKeyset(workspaceId, serverId, toolName, cursorTs, cursorId, older, limit);
        }
        return findKeyset(workspaceId, serverId, toolName, cursorTs, cursorId, older, Integer.MAX_VALUE).stream()
                .filter(r -> userId == null || userId.equals(r.getUserId()))
                .filter(r -> traceId == null || traceId.equals(r.getTraceId()))
                .limit(Math.max(1, limit))
                .toList();
    }

    /** the containment filter value for the rows that carry none (written before the field, or by an older gateway). */
    String NOT_RECORDED = "not_recorded";

    /**
     * {@link #findKeyset(String, String, String, String, String, Instant, String, boolean, int)} narrowed to one
     * containment ({@code McpContainment.wire()}), or to {@link #NOT_RECORDED}. A null filter is no narrowing. The
     * default filters in memory; the JDBC repository adds it to its query.
     */
    default List<McpToolCallRecord> findKeyset(String workspaceId, String serverId, String toolName, String userId,
                                               String traceId, String containment, Instant cursorTs, String cursorId,
                                               boolean older, int limit) {
        if (containment == null) {
            return findKeyset(workspaceId, serverId, toolName, userId, traceId, cursorTs, cursorId, older, limit);
        }
        return findKeyset(workspaceId, serverId, toolName, userId, traceId, cursorTs, cursorId, older,
                Integer.MAX_VALUE).stream()
                .filter(r -> NOT_RECORDED.equals(containment) ? r.getContainment() == null
                        : containment.equals(r.getContainment()))
                .limit(Math.max(1, limit))
                .toList();
    }

    private static boolean seekLess(McpToolCallRecord r, Instant ts, String id) {
        int c = r.getTimestamp().compareTo(ts);
        return c < 0 || (c == 0 && r.getId().compareTo(id) < 0);
    }

    private static boolean seekGreater(McpToolCallRecord r, Instant ts, String id) {
        int c = r.getTimestamp().compareTo(ts);
        return c > 0 || (c == 0 && r.getId().compareTo(id) > 0);
    }

    private List<McpToolCallRecord> matching(String workspaceId, String serverId, String toolName) {
        return findAll().stream()
                .filter(r -> workspaceId == null || workspaceId.equals(r.getWorkspaceId()))
                .filter(r -> serverId == null || serverId.equals(r.getServerId()))
                .filter(r -> toolName == null || toolName.equals(r.getToolName()))
                // Newest first, ties by id, as the SQL: with offset paging a loose order can repeat or skip a row.
                .sorted(java.util.Comparator.comparing(McpToolCallRecord::getTimestamp,
                                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
                        .thenComparing(McpToolCallRecord::getId,
                                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .toList();
    }
}