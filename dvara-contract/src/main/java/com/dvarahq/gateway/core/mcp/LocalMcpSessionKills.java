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
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The default {@link McpSessionKills}: the kills this gateway made, in memory, each for a fixed lifetime. Other
 * gateways never hear of them, and no task is cancelled from outside.
 *
 * <p>At most {@link #MAX_KILLS} kills are held; past it the expired go first, then the oldest.
 */
public final class LocalMcpSessionKills implements McpSessionKills {

    /** Kills held at most. */
    static final int MAX_KILLS = 100_000;

    private final long lifetimeMillis;
    private final LongSupplier nowMillis;
    private final Map<String, Long> kills = new ConcurrentHashMap<>();

    /**
     * @param lifetime  how long a kill holds; {@link #DEFAULT_LIFETIME} when null
     * @param nowMillis the clock, in milliseconds
     */
    public LocalMcpSessionKills(Duration lifetime, LongSupplier nowMillis) {
        this.lifetimeMillis = (lifetime == null ? DEFAULT_LIFETIME : lifetime).toMillis();
        this.nowMillis = nowMillis != null ? nowMillis : System::currentTimeMillis;
    }

    @Override
    public void kill(String workspaceId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        long now = nowMillis.getAsLong();
        kills.put(key(workspaceId, sessionId), now);
        if (kills.size() > MAX_KILLS) {
            trim(now);
        }
    }

    @Override
    public boolean isKilled(String workspaceId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String key = key(workspaceId, sessionId);
        Long at = kills.get(key);
        if (at == null) {
            return false;
        }
        if (nowMillis.getAsLong() - at < lifetimeMillis) {
            return true;
        }
        kills.remove(key, at);
        return false;
    }

    /** Always false: only an operator cancels a task from outside, and this gateway hears of none. */
    @Override
    public boolean isTaskCancelled(String workspaceId, String taskRef) {
        return false;
    }

    /** Kills held now, expired ones included until they are next read or trimmed. */
    public int size() {
        return kills.size();
    }

    private static String key(String workspaceId, String sessionId) {
        return (workspaceId == null ? "" : workspaceId) + ':' + sessionId;
    }

    private synchronized void trim(long now) {
        if (kills.size() <= MAX_KILLS) {
            return;
        }
        kills.values().removeIf(at -> now - at >= lifetimeMillis);
        int excess = kills.size() - MAX_KILLS * 9 / 10;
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
