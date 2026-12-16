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
package com.dvarahq.core.gemini;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Remembers which API key created each Gemini context cache through the gateway.
 *
 * <p>A Gemini context cache ({@code cachedContents/...}) holds content at Google. The gateway can check that
 * content only when the cache is created through it. So the gateway lets a request name a cache only when this
 * registry says the same API key created it there, and the cache has not expired.
 *
 * <p>The default keeps the entries in the memory of one process, so it serves one gateway instance. A gateway
 * that runs several instances behind a load balancer registers a registry they share.
 */
public interface GeminiCacheRegistry {

    /**
     * Keeps an entry, replacing any entry with the same name.
     *
     * @throws com.dvarahq.core.exception.GatewayException when the registry cannot keep it, for example when it
     *                                                     is full
     */
    void put(CacheEntry entry);

    /** The entry with this name, or empty when there is none or it has expired. */
    Optional<CacheEntry> get(String name);

    /** The entries this API key created that have not expired, oldest first. */
    List<CacheEntry> list(String apiKeyId);

    /** Forgets the entry with this name. Nothing happens when there is none. */
    void delete(String name);

    /**
     * One cache, as the gateway remembers it.
     *
     * @param name        Google's name for the cache, such as {@code cachedContents/abc123}
     * @param workspaceId the workspace of the key that created it; may be null
     * @param apiKeyId    the id of the API key that created it
     * @param model       the model the caller named when it created the cache, without {@code models/}
     * @param provider    the name of the provider the cache was created on
     * @param expiresAt   when Google drops the cache
     */
    record CacheEntry(String name, String workspaceId, String apiKeyId, String model, String provider,
                      Instant expiresAt) {

        /** The same entry with another expiry. */
        public CacheEntry withExpiresAt(Instant expiresAt) {
            return new CacheEntry(name, workspaceId, apiKeyId, model, provider, expiresAt);
        }
    }
}
