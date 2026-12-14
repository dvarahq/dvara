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

import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSession;
import com.dvarahq.gateway.core.a2a.A2aSessionKillStore;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.session.SessionKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A2A session tracker: records one entry per hop in memory on this pod, and keeps the kill switch.
 *
 * <p>Kills also go to an {@link A2aSessionKillStore} when one is given, which the datasource provides.
 * A kill made on any pod, or before this pod restarted, is then refused here too, and remembered locally once
 * seen. The store is asked only for a session this pod has not seen killed. If the store cannot be reached, a
 * kill is still enforced on the pod that made it. Hop counts and timelines stay per pod; the control plane derives
 * sessions from {@code a2a_hops}.</p>
 *
 * <p>Sessions and kills are keyed by workspace and session id ({@link SessionKey}). The id is
 * the client's choice, so keyed by the id alone a loop auto-kill in one workspace refused every other
 * workspace's hops under that id, and their hops were merged into one session.
 */
public class DefaultA2aSessionTracker implements A2aSessionTracker {

    /** Sweep at most once a minute unless the map is over capacity. */
    private static final long SWEEP_INTERVAL_MILLIS = 60_000;

    private final ConcurrentHashMap<String, A2aSession> sessions = new ConcurrentHashMap<>();
    /** Kill → when it was last set or tried. A kill nobody has tried for the TTL is swept. */
    private final ConcurrentHashMap<String, Long> killed = new ConcurrentHashMap<>();
    private static final Logger log = LoggerFactory.getLogger(DefaultA2aSessionTracker.class);

    private final java.util.function.LongSupplier nowMillis;
    private final long idleTtlMillis;
    private final int maxSessions;
    /** Null on a pod with no datasource: kills stay on this pod. */
    private final A2aSessionKillStore killStore;
    private final AtomicBoolean storeReadWarned = new AtomicBoolean();
    private volatile long lastSweepMillis;
    /** Where a kill is also held so every plane on this gateway refuses the session. */
    private volatile com.dvarahq.gateway.core.session.SessionKillIndex killIndex;

    public void setKillIndex(com.dvarahq.gateway.core.session.SessionKillIndex killIndex) {
        this.killIndex = killIndex;
    }

    /** One hour idle and 10,000 sessions; kills stay on this pod. */
    public DefaultA2aSessionTracker() {
        this((A2aSessionKillStore) null);
    }

    /** One hour idle and 10,000 sessions; kills are also saved to {@code killStore} when it is not null. */
    public DefaultA2aSessionTracker(A2aSessionKillStore killStore) {
        this(System::currentTimeMillis, java.util.concurrent.TimeUnit.MINUTES.toMillis(60), 10_000, killStore);
    }

    DefaultA2aSessionTracker(java.util.function.LongSupplier nowMillis, long idleTtlMillis, int maxSessions) {
        this(nowMillis, idleTtlMillis, maxSessions, null);
    }

    DefaultA2aSessionTracker(java.util.function.LongSupplier nowMillis, long idleTtlMillis, int maxSessions,
                                A2aSessionKillStore killStore) {
        this.nowMillis = nowMillis;
        this.idleTtlMillis = idleTtlMillis;
        this.maxSessions = maxSessions;
        this.killStore = killStore;
    }

    @Override
    public void recordHop(A2aRequest request, A2aResponse response) {
        String sessionId = request.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        long nowMs = nowMillis.getAsLong();
        sweepIdle(nowMs);

        String key = SessionKey.of(request.getWorkspaceId(), sessionId);
        sessions.compute(key, (k, existing) -> {
            Instant now = Instant.ofEpochMilli(nowMs);
            A2aSession s = existing != null ? existing : A2aSession.builder()
                    .sessionId(sessionId).workspaceId(request.getWorkspaceId()).firstSeen(now)
                    .distinctAgents(ConcurrentHashMap.newKeySet())
                    .distinctSkills(ConcurrentHashMap.newKeySet())
                    .active(true).build();
            s.setLastSeen(now);
            s.setHopCount(s.getHopCount() + 1);
            if (response != null) {
                s.setTotalLatencyMs(s.getTotalLatencyMs() + response.getLatencyMs());
                if (response.getErrorCode() != null || response.getHttpStatus() >= 400) {
                    s.setErrorCount(s.getErrorCount() + 1);
                }
            }
            if (request.getTargetAgentId() != null) s.getDistinctAgents().add(request.getTargetAgentId());
            if (request.getSkill() != null) s.getDistinctSkills().add(request.getSkill());
            s.setActive(!killed.containsKey(k));
            return s;
        });
    }

    @Override
    public Optional<A2aSession> getSession(String workspaceId, String sessionId) {
        return Optional.ofNullable(sessions.get(SessionKey.of(workspaceId, sessionId)));
    }

    @Override
    public List<A2aSession> getActiveSessions() {
        return sessions.values().stream().filter(A2aSession::isActive).toList();
    }

    @Override
    public List<A2aSession> getAllSessions() {
        return new ArrayList<>(sessions.values());
    }

    @Override
    public List<A2aSession> getSessionsByWorkspaceId(String workspaceId) {
        return sessions.values().stream()
                .filter(s -> workspaceId != null && workspaceId.equals(s.getWorkspaceId()))
                .toList();
    }

    @Override
    public void killSession(String workspaceId, String sessionId) {
        String key = SessionKey.of(workspaceId, sessionId);
        killed.put(key, nowMillis.getAsLong());
        A2aSession s = sessions.get(key);
        if (s != null) {
            s.setActive(false);
        }
        var index = killIndex;
        if (index != null) {
            index.killLocal(workspaceId, sessionId);
        }
        if (killStore != null) {
            try {
                killStore.kill(workspaceId, sessionId);
            } catch (RuntimeException e) {
                log.warn("An A2A session kill was not saved to the database, so only this pod refuses the session: "
                        + "workspace={} session={}", workspaceId, sessionId, e);
            }
        }
    }

    @Override
    public boolean isKilled(String workspaceId, String sessionId) {
        if (sessionId == null) {
            return false;
        }
        String key = SessionKey.of(workspaceId, sessionId);
        // Trying a killed session keeps its kill; one nobody tries for the TTL is swept.
        if (killed.computeIfPresent(key, (k, v) -> nowMillis.getAsLong()) != null) {
            return true;
        }
        if (killStore == null || !killedInStore(workspaceId, sessionId)) {
            return false;
        }
        // Killed on another pod, or before this pod restarted: remember it here.
        killed.put(key, nowMillis.getAsLong());
        return true;
    }

    private boolean killedInStore(String workspaceId, String sessionId) {
        try {
            return killStore.isKilled(workspaceId, sessionId);
        } catch (RuntimeException e) {
            if (storeReadWarned.compareAndSet(false, true)) {
                log.warn("Could not read A2A session kills from the database. This pod enforces only the kills it "
                        + "holds until the database answers again. Further failures are not logged.", e);
            }
            return false;
        }
    }

    /**
     * Drops sessions idle for the TTL and kills nobody has tried for it, and holds the session map at its
     * capacity. The kill set was never pruned, and at capacity every new session scanned the whole map to evict one.
     * This runs once a minute, or when over capacity, and then trims to 90%.
     */
    private void sweepIdle(long now) {
        if (sessions.size() <= maxSessions && now - lastSweepMillis < SWEEP_INTERVAL_MILLIS) {
            return;
        }
        lastSweepMillis = now;
        long cutoff = now - idleTtlMillis;
        sessions.values().removeIf(s -> s.getLastSeen() == null || s.getLastSeen().toEpochMilli() < cutoff);
        killed.values().removeIf(touched -> touched < cutoff);
        if (sessions.size() > maxSessions) {
            sessions.entrySet().stream()
                    .sorted(Comparator.<java.util.Map.Entry<String, A2aSession>>comparingLong(
                            e -> e.getValue().getLastSeen().toEpochMilli()))
                    .limit(sessions.size() - maxSessions * 9L / 10)
                    .map(java.util.Map.Entry::getKey)
                    .toList()
                    .forEach(sessions::remove);
        }
    }

    int killedCount() {
        return killed.size();
    }
}
