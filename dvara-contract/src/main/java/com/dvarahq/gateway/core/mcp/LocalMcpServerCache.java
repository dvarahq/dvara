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

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The default {@link McpServerCache}: this gateway's memory, each entry for a fixed lifetime. Other gateways never
 * see what it holds, and a drop reaches this gateway only.
 *
 * <p>A missing server is not held, so a server added at the source is found on the next call. Each read returns a
 * copy, so a caller that changes the server it got does not change what is held. At most {@link #MAX_ENTRIES} entries
 * are held; past it the expired go first, then the oldest.
 */
public final class LocalMcpServerCache implements McpServerCache {

    /** Entries held at most. */
    static final int MAX_ENTRIES = 10_000;

    private record Entry(McpServer server, long loadedAt) {
    }

    private final Source source;
    private final long lifetimeMillis;
    private final LongSupplier nowMillis;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    /**
     * @param source    where a server not held is read from
     * @param lifetime  how long an entry holds; {@link #DEFAULT_LIFETIME} when null, and nothing is held when zero
     * @param nowMillis the clock, in milliseconds
     */
    public LocalMcpServerCache(Source source, Duration lifetime, LongSupplier nowMillis) {
        this.source = Objects.requireNonNull(source, "source");
        this.lifetimeMillis = Math.max(0, (lifetime == null ? DEFAULT_LIFETIME : lifetime).toMillis());
        this.nowMillis = nowMillis != null ? nowMillis : System::currentTimeMillis;
    }

    @Override
    public Optional<McpServer> get(String serverId, String workspaceId) {
        String key = key(serverId, workspaceId);
        long now = nowMillis.getAsLong();
        Entry held = entries.get(key);
        if (held != null) {
            if (now - held.loadedAt() < lifetimeMillis) {
                return Optional.of(copy(held.server()));
            }
            entries.remove(key, held);
        }
        Optional<McpServer> loaded = source.find(serverId, workspaceId);
        if (loaded.isPresent() && lifetimeMillis > 0) {
            entries.put(key, new Entry(copy(loaded.get()), now));
            if (entries.size() > MAX_ENTRIES) {
                trim(now);
            }
        }
        return loaded;
    }

    @Override
    public void invalidate(String serverId, String workspaceId) {
        entries.remove(key(serverId, workspaceId));
    }

    @Override
    public void invalidateAll() {
        entries.clear();
    }

    /** Entries held now, expired ones included until they are next read or trimmed. */
    public int size() {
        return entries.size();
    }

    private static String key(String serverId, String workspaceId) {
        return serverId + ':' + workspaceId;
    }

    private static McpServer copy(McpServer server) {
        return server.toBuilder().build();
    }

    private synchronized void trim(long now) {
        if (entries.size() <= MAX_ENTRIES) {
            return;
        }
        entries.values().removeIf(entry -> now - entry.loadedAt() >= lifetimeMillis);
        int excess = entries.size() - MAX_ENTRIES * 9 / 10;
        if (excess > 0) {
            entries.entrySet().stream()
                    .sorted(Map.Entry.comparingByValue(java.util.Comparator.comparingLong(Entry::loadedAt)))
                    .limit(excess)
                    .map(Map.Entry::getKey)
                    .toList()
                    .forEach(entries::remove);
        }
    }
}
