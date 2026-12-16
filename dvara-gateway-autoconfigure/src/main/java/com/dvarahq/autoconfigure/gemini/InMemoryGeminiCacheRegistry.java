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
package com.dvarahq.autoconfigure.gemini;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.gemini.GeminiCacheRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Gemini context cache entries kept in the memory of this process.
 *
 * <p>An entry is forgotten when its cache expires. The store holds at most {@code maxEntries}; when it is full, a
 * new cache is refused until others expire or are deleted.
 *
 * <p>It serves one gateway instance. A cache created on one instance cannot be named on another, and a restart
 * forgets every entry, so the caches made before it can no longer be named. A gateway with several instances
 * registers a {@link GeminiCacheRegistry} they share.
 */
public class InMemoryGeminiCacheRegistry implements GeminiCacheRegistry {

    private static final Logger log = LoggerFactory.getLogger(InMemoryGeminiCacheRegistry.class);

    public static final int DEFAULT_MAX_ENTRIES = 100_000;

    private final int maxEntries;
    private final Clock clock;
    private final Map<String, CacheEntry> entries = new LinkedHashMap<>();

    public InMemoryGeminiCacheRegistry(int maxEntries) {
        this(maxEntries, Clock.systemUTC());
    }

    InMemoryGeminiCacheRegistry(int maxEntries, Clock clock) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("The Gemini context cache registry's size must be positive");
        }
        this.maxEntries = maxEntries;
        this.clock = clock;
        log.info("Gemini context caches created through the gateway are remembered IN MEMORY, up to {}. They are "
                + "forgotten on restart and are not shared with other instances.", maxEntries);
    }

    @Override
    public synchronized void put(CacheEntry entry) {
        dropExpired(clock.instant());
        if (!entries.containsKey(entry.name()) && entries.size() >= maxEntries) {
            throw new GatewayException("RATE_LIMIT_EXCEEDED", "This gateway remembers as many Gemini context caches as "
                    + "it can (" + maxEntries + "). Delete caches that are no longer needed, or try again later.");
        }
        entries.put(entry.name(), entry);
    }

    @Override
    public synchronized Optional<CacheEntry> get(String name) {
        dropExpired(clock.instant());
        return Optional.ofNullable(entries.get(name));
    }

    @Override
    public synchronized List<CacheEntry> list(String apiKeyId) {
        dropExpired(clock.instant());
        return entries.values().stream().filter(e -> e.apiKeyId().equals(apiKeyId)).toList();
    }

    @Override
    public synchronized void delete(String name) {
        entries.remove(name);
    }

    private void dropExpired(Instant now) {
        entries.values().removeIf(e -> !e.expiresAt().isAfter(now));
    }
}
