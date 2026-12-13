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

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * A session hop budget kept in this process: for a gateway with no cluster, and for tests. A count
 * is dropped after an hour idle, as the shared one is, and at most 100,000 sessions are held.
 */
public final class InMemorySessionHopBudgetStore implements SessionHopBudgetStore {

    private static final long IDLE_MILLIS = 60 * 60 * 1000L;
    private static final int MAX_SESSIONS = 100_000;

    private record Count(long hops, long lastSeenMillis) {
    }

    private final ConcurrentHashMap<String, Count> counts = new ConcurrentHashMap<>();
    private final LongSupplier nowMillis;

    public InMemorySessionHopBudgetStore() {
        this(System::currentTimeMillis);
    }

    InMemorySessionHopBudgetStore(LongSupplier nowMillis) {
        this.nowMillis = nowMillis;
    }

    @Override
    public Reservation reserve(String key, long limit) {
        long now = nowMillis.getAsLong();
        sweep(now);
        Reservation[] out = new Reservation[1];
        counts.compute(key, (k, c) -> {
            long hops = c == null || now - c.lastSeenMillis() > IDLE_MILLIS ? 0 : c.hops();
            if (hops >= limit) {
                out[0] = new Reservation(Outcome.EXCEEDED, hops);
                return new Count(hops, now);
            }
            out[0] = new Reservation(Outcome.RESERVED, hops + 1);
            return new Count(hops + 1, now);
        });
        return out[0];
    }

    @Override
    public void release(String key) {
        counts.computeIfPresent(key, (k, c) -> new Count(Math.max(0, c.hops() - 1), c.lastSeenMillis()));
    }

    private void sweep(long now) {
        if (counts.size() > MAX_SESSIONS) {
            counts.entrySet().removeIf(e -> now - e.getValue().lastSeenMillis() > IDLE_MILLIS);
            if (counts.size() > MAX_SESSIONS) {
                // A flood of session ids: drop the longest idle, down to 90%, rather than grow without bound.
                counts.entrySet().stream()
                        .sorted(java.util.Comparator.comparingLong(e -> e.getValue().lastSeenMillis()))
                        .limit(counts.size() - MAX_SESSIONS * 9L / 10)
                        .map(java.util.Map.Entry::getKey)
                        .toList()
                        .forEach(counts::remove);
            }
        }
    }
}
