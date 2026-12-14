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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aRequest;

import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory (per-pod), delegation-chain-aware A2A loop detector. The unit is an
 * agent hop ({@code targetAgentId::skill}); it catches three runaway patterns per session:
 * <ol>
 *   <li><b>repetition</b> — the same agent/skill hopped to N times consecutively;</li>
 *   <li><b>cycle</b> — a delegation cycle (A→B→A→B…) repeated K times;</li>
 *   <li><b>rate</b> — more than R hops/minute in one session.</li>
 * </ol>
 * Works like the MCP plane's loop guard, and is judged by the same settings: the hop's key, then its
 * workspace, then the gateway's ({@link #setSettings}). With no settings it keeps the fixed values below.
 */
public class DefaultA2aLoopDetector implements A2aLoopDetector {

    private static final int REPETITION_THRESHOLD = 5;
    private static final int CYCLE_MAX_LENGTH = 4;
    private static final int CYCLE_REPETITIONS = 3;
    private static final int MAX_CALLS_PER_MINUTE = 60;
    private static final int HISTORY_SIZE = 100;

    private final ConcurrentHashMap<String, SessionHistory> histories = new ConcurrentHashMap<>();

    /**
     * Workspace and session together. The session id is chosen by the caller, so keyed alone one
     * workspace could trip another's loop detection, or block its calls, by reusing its session id. The deny-list
     * and the kill store are keyed the same way.
     */
    static final String SEP = "\u0000";

    static String key(String workspaceId, String sessionId) {
        return (workspaceId == null ? "" : workspaceId) + SEP + sessionId;
    }

    /** Sweep at most once a minute unless the map is over capacity. */
    private static final long SWEEP_INTERVAL_MILLIS = 60_000;

    private final java.util.function.LongSupplier nowMillis;
    private final long idleTtlMillis;
    private final int maxSessions;
    private volatile long lastSweepMillis;

    /** One hour idle and 10,000 sessions, the MCP plane's documented defaults. */
    public DefaultA2aLoopDetector() {
        this(System::currentTimeMillis, java.util.concurrent.TimeUnit.MINUTES.toMillis(60), 10_000);
    }

    DefaultA2aLoopDetector(java.util.function.LongSupplier nowMillis, long idleTtlMillis, int maxSessions) {
        this.nowMillis = nowMillis;
        this.idleTtlMillis = idleTtlMillis;
        this.maxSessions = maxSessions;
    }

    /** The rules, as {@link com.dvarahq.gateway.core.session.LoopRules} so the cluster judges hops the same way. */
    static final com.dvarahq.gateway.core.session.LoopRules RULES = new com.dvarahq.gateway.core.session.LoopRules(
            REPETITION_THRESHOLD, CYCLE_MAX_LENGTH, CYCLE_REPETITIONS, MAX_CALLS_PER_MINUTE, HISTORY_SIZE);

    /** The loop-guard settings MCP uses, or null to judge every hop by {@link #RULES}. */
    private volatile com.dvarahq.gateway.core.session.LoopSettings settings;

    public void setSettings(com.dvarahq.gateway.core.session.LoopSettings settings) {
        this.settings = settings;
    }

    /** The rules for this hop; null when loop detection is off for its workspace. */
    private com.dvarahq.gateway.core.session.LoopRules rulesFor(A2aRequest request) {
        var s = settings;
        return s == null ? RULES : s.rulesFor(request.getWorkspaceId(), request.getApiKeyId());
    }

    @Override
    public boolean killsSession(A2aRequest request, A2aLoopDetectionResult result) {
        if (!result.loopDetected() || "rate".equals(result.loopType())) {
            return false;
        }
        var s = settings;
        return s == null || s.autoKill(request.getWorkspaceId(), request.getApiKeyId());
    }

    /** The history every gateway shares, or null to judge on this pod's history alone. */
    private volatile com.dvarahq.gateway.core.session.LoopHistoryStore historyStore;

    public void setHistoryStore(com.dvarahq.gateway.core.session.LoopHistoryStore historyStore) {
        this.historyStore = historyStore;
    }

    @Override
    public A2aLoopDetectionResult evaluate(A2aRequest request) {
        String sessionId = request.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return A2aLoopDetectionResult.NO_LOOP;
        }

        com.dvarahq.gateway.core.session.LoopRules rules = rulesFor(request);
        if (rules == null) {
            return A2aLoopDetectionResult.NO_LOOP;
        }
        String hopKey = safe(request.getTargetAgentId()) + "::" + safe(request.getSkill());
        // The chain the hop was made from, so identical siblings of one chain count as one hop.
        String parent = parentOf(request.getDelegation());
        long now = nowMillis.getAsLong();
        sweepIdleSessions(now);
        // The cluster's history first, outside the lock: with hops spread over pods, this pod's history
        // holds only the hops that landed here. Null when the cluster could not answer in time.
        var store = historyStore;
        com.dvarahq.gateway.core.session.LoopRules.Verdict shared = store == null ? null
                : store.appendAndEvaluate("a2a|" + com.dvarahq.gateway.core.session.SessionKey.of(
                        request.getWorkspaceId(), sessionId), hopKey, parent, now, rules);
        SessionHistory history = histories.computeIfAbsent(key(request.getWorkspaceId(), sessionId), k -> new SessionHistory(now));

        synchronized (history) {
            history.lastSeenMillis = now;
            // The pod's own history is kept either way: it is what a hop is judged on when the cluster cannot answer.
            // A refused hop is not history: counting it kept a retrying caller over the limit.
            com.dvarahq.gateway.core.session.LoopRules.Verdict local =
                    rules.appendAndEvaluate(history.entries, hopKey, parent, now);
            return result(shared != null ? shared : local, hopKey, sessionId, rules);
        }
    }

    /**
     * A hash of the verified chain a hop arrived with, or null for a hop with none (a root, or the guard off).
     * Each hop is written with its length, so no two chains give the same text.
     */
    static String parentOf(com.dvarahq.gateway.core.a2a.A2aDelegationChain chain) {
        if (chain == null || chain.entries() == null || chain.entries().isEmpty()) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        for (var hop : chain.entries()) {
            String agent = safe(hop.agent());
            text.append(agent.length()).append(':').append(agent);
            if (hop.skill() == null) {
                text.append('-');
            } else {
                text.append(hop.skill().length()).append(':').append(hop.skill());
            }
            text.append(';');
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every JDK", e);
        }
    }

    private static A2aLoopDetectionResult result(com.dvarahq.gateway.core.session.LoopRules.Verdict verdict,
                                                 String hopKey, String sessionId,
                                                 com.dvarahq.gateway.core.session.LoopRules rules) {
        if (!verdict.loopDetected()) {
            return A2aLoopDetectionResult.NO_LOOP;
        }
        return switch (verdict.loopType()) {
            case "repetition" -> A2aLoopDetectionResult.detected("repetition",
                    "Hop '" + hopKey + "' repeated " + rules.repetitionThreshold() + " times consecutively",
                    sessionId);
            case "cycle" -> A2aLoopDetectionResult.detected("cycle",
                    "Delegation cycle of length " + verdict.length() + " repeated " + verdict.repetitions() + " times",
                    sessionId);
            default -> A2aLoopDetectionResult.detected("rate",
                    "Exceeded " + rules.maxCallsPerMinute() + " hops/minute in session", sessionId);
        };
    }

    /**
     * Session ids are the client's choice, so a history is dropped once idle for the TTL and the map is held
     * at its capacity. The sweep runs once a minute, or when the map is over capacity, and then trims to 90% so a
     * flood of new ids does not sort the map on every hop.
     */
    private void sweepIdleSessions(long now) {
        if (histories.size() <= maxSessions && now - lastSweepMillis < SWEEP_INTERVAL_MILLIS) {
            return;
        }
        lastSweepMillis = now;
        long idleCutoff = now - idleTtlMillis;
        histories.entrySet().removeIf(e -> e.getValue().lastSeenMillis < idleCutoff);
        if (histories.size() > maxSessions) {
            histories.entrySet().stream()
                    .sorted(java.util.Comparator.<java.util.Map.Entry<String, SessionHistory>>comparingLong(
                            e -> e.getValue().lastSeenMillis))
                    .limit(histories.size() - maxSessions * 9L / 10)
                    .map(java.util.Map.Entry::getKey)
                    .toList()
                    .forEach(histories::remove);
        }
    }

    int sessionCount() {
        return histories.size();
    }

    int historySize(String workspaceId, String sessionId) {
        SessionHistory h = histories.get(key(workspaceId, sessionId));
        return h == null ? 0 : h.entries.size();
    }

    /** Clears one workspace's history for the session. Another workspace using the same session id keeps its own. */
    @Override
    public void reset(String workspaceId, String sessionId) {
        histories.remove(key(workspaceId, sessionId));
    }

    private static String safe(String s) {
        return s != null ? s : "";
    }

    /**
     * Per-session history of hops, in the format {@link com.dvarahq.gateway.core.session.LoopRules#appendAndEvaluate}
     * keeps (the one the cluster keeps too).
     */
    private static final class SessionHistory {
        private final java.util.List<String> entries = new java.util.ArrayList<>();
        volatile long lastSeenMillis;

        SessionHistory(long now) {
            this.lastSeenMillis = now;
        }
    }
}
