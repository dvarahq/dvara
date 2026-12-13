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
package com.dvarahq.gateway.core.session;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The one answer on a gateway to "is this session killed?", for every plane.
 *
 * <p>A session is a workspace and a session id. An agent sends the same {@code X-Session-Id} to its model, its
 * tools and its peers, so a kill is a kill of the session, not of one plane's view of it. Until 1.8.5 each plane
 * read only its own deny-list key: a session killed from the MCP sessions page went on delegating to peers, and
 * one killed on the A2A plane went on calling tools.
 *
 * <p>A session is killed if any source holds it:
 * <ol>
 *   <li><b>local</b>: a kill this gateway made (loop auto-kill), held for the kill lifetime. The gateway also
 *       forwards it to the control plane, which puts it on the list for every other gateway.</li>
 *   <li><b>relay</b>: a kill another gateway in this cluster made or saw first, held for the kill lifetime
 *       from when it was made. The relay is untrusted, so it can only add kills, never lift one.</li>
 *   <li><b>deny-list</b>: the signed revocation list, under both keys a kill is published with,
 *       {@link SessionKey#of} (made on the MCP plane) and {@link SessionKey#a2a} (made on the A2A plane).</li>
 * </ol>
 *
 * <p>Only memory is read: two or three hash lookups, nothing that can block or fail on the request path.
 */
public final class SessionKillIndex {

    /** Where a kill came from, for the enforcement audit event and metrics. */
    public enum Source {
        LOCAL, RELAY, DENY_LIST;

        /** The lower-case name used in audit payloads and metric tags. */
        public String tag() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** A kill in force: where it came from, and when it was made where that is known (else {@code 0}). */
    public record Kill(Source source, long killedAtMillis) {
    }

    /** How long a kill holds: the default of {@code dvara.internal.deny-list.session-kill-retention}. */
    public static final Duration DEFAULT_LIFETIME = Duration.ofHours(24);

    /** Local kills held at most; past it the expired go first, then the oldest. */
    static final int LOCAL_CAP = 100_000;

    /** {@link SessionDenyList#NONE} on a gateway with no control plane: then only local and relayed kills hold. */
    private final SessionDenyList denyList;
    private final long lifetimeMillis;
    private final LongSupplier nowMillis;
    private final Map<String, Long> local = new ConcurrentHashMap<>();
    private final Map<String, Long> relayed = new ConcurrentHashMap<>();
    /** Told of each local kill, to relay it to the other gateways; never on the request path's critical work. */
    private final java.util.List<java.util.function.BiConsumer<String, Long>> localKillListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    public SessionKillIndex(SessionDenyList denyList, Duration lifetime) {
        this(denyList, lifetime, System::currentTimeMillis);
    }

    public SessionKillIndex(SessionDenyList denyList, Duration lifetime, LongSupplier nowMillis) {
        this.denyList = denyList == null ? SessionDenyList.NONE : denyList;
        this.lifetimeMillis = (lifetime == null ? DEFAULT_LIFETIME : lifetime).toMillis();
        this.nowMillis = nowMillis;
    }

    /** A kill made on this gateway. Refused here at once, on every plane, for the kill lifetime. */
    public void killLocal(String workspaceId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        long now = nowMillis.getAsLong();
        String key = SessionKey.of(workspaceId, sessionId);
        local.put(key, now);
        if (local.size() > LOCAL_CAP) {
            trim(local, now);
        }
        for (var listener : localKillListeners) {
            try {
                listener.accept(key, now);
            } catch (RuntimeException e) {
                // Relaying is the fast path only; the kill holds here and still goes to the control plane.
            }
        }
    }

    /**
     * A kill another gateway relayed, keyed {@link SessionKey#of}, made at {@code killedAtMillis}. A kill already
     * past its lifetime is ignored; an earlier time for the same session is kept.
     */
    public void recordRelayed(String key, long killedAtMillis) {
        if (key == null || key.isBlank()) {
            return;
        }
        long now = nowMillis.getAsLong();
        long at = killedAtMillis <= 0 || killedAtMillis > now ? now : killedAtMillis;
        if (now - at >= lifetimeMillis) {
            return;
        }
        relayed.merge(key, at, Math::min);
        if (relayed.size() > LOCAL_CAP) {
            trim(relayed, now);
        }
    }

    /** Whether a kill of this session, keyed {@link SessionKey#of}, is held locally or from the relay. */
    public boolean holdsInMemory(String key) {
        return key != null && (local.containsKey(key) || relayed.containsKey(key));
    }

    /** Called with the key and time of every kill this gateway makes, for the relay. */
    public void addLocalKillListener(java.util.function.BiConsumer<String, Long> listener) {
        localKillListeners.add(listener);
    }

    /** Whether this workspace's session is killed, on any plane. */
    public boolean isKilled(String workspaceId, String sessionId) {
        return find(workspaceId, sessionId).isPresent();
    }

    /** The kill in force on this session, if any; a local kill is reported before a deny-list one. */
    public Optional<Kill> find(String workspaceId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String key = SessionKey.of(workspaceId, sessionId);
        Long at = local.get(key);
        if (at != null) {
            if (nowMillis.getAsLong() - at < lifetimeMillis) {
                return Optional.of(new Kill(Source.LOCAL, at));
            }
            local.remove(key, at);
        }
        Long relayedAt = relayed.get(key);
        if (relayedAt != null) {
            if (nowMillis.getAsLong() - relayedAt < lifetimeMillis) {
                return Optional.of(new Kill(Source.RELAY, relayedAt));
            }
            relayed.remove(key, relayedAt);
        }
        if (denyList.denied(key)) {
            return Optional.of(new Kill(Source.DENY_LIST, 0L));
        }
        return Optional.empty();
    }

    /** How long a kill holds. */
    public Duration lifetime() {
        return Duration.ofMillis(lifetimeMillis);
    }

    /** Local kills held now, expired ones included until they are next read or trimmed. */
    public int localCount() {
        return local.size();
    }

    /** Relayed kills held now, expired ones included until they are next read or trimmed. */
    public int relayedCount() {
        return relayed.size();
    }

    private synchronized void trim(Map<String, Long> kills, long now) {
        if (kills.size() <= LOCAL_CAP) {
            return;
        }
        kills.values().removeIf(at -> now - at >= lifetimeMillis);
        int excess = kills.size() - LOCAL_CAP * 9 / 10;
        if (excess > 0) {
            kills.entrySet().stream()
                    .sorted(Map.Entry.comparingByValue())
                    .limit(excess)
                    .map(Map.Entry::getKey)
                    .toList()
                    .forEach(kills::remove);
        }
    }
}
