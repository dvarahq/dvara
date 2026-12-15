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
package com.dvarahq.ratelimit;

import com.dvarahq.core.ratelimit.ConcurrentStreamLimiter;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts open streams per workspace in this process.
 *
 * <p>Each replica counts its own streams, so N replicas behind a load balancer admit N times the limit. To
 * share the count, register another {@link ConcurrentStreamLimiter} bean; this one stands down when one is
 * present.
 */
public class InProcessConcurrentStreamLimiter implements ConcurrentStreamLimiter {

    /** One counter per workspace seen. Kept at zero rather than removed, so a release never races a removal. */
    private final ConcurrentHashMap<String, AtomicInteger> open = new ConcurrentHashMap<>();

    @Override
    public Optional<Permit> tryAcquire(String workspaceId, int limit) {
        AtomicInteger count = open.computeIfAbsent(workspaceId, id -> new AtomicInteger());
        while (true) {
            int current = count.get();
            if (limit > 0 && current >= limit) {
                return Optional.empty();
            }
            if (count.compareAndSet(current, current + 1)) {
                break;
            }
        }
        AtomicBoolean released = new AtomicBoolean();
        return Optional.of(() -> {
            if (released.compareAndSet(false, true)) {
                count.decrementAndGet();
            }
        });
    }

    @Override
    public int openStreams(String workspaceId) {
        AtomicInteger count = open.get(workspaceId);
        return count == null ? 0 : count.get();
    }
}
