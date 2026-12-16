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
import com.dvarahq.core.gemini.GeminiCacheRegistry.CacheEntry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryGeminiCacheRegistryTest {

    /** A clock the test moves. */
    private static final class MovingClock extends Clock {
        private Instant now = Instant.parse("2026-12-16T10:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private final MovingClock clock = new MovingClock();

    private CacheEntry entry(String name, String key, Duration ttl) {
        return new CacheEntry(name, "ws-1", key, "gemini-2.5-flash", "gemini", clock.instant().plus(ttl));
    }

    @Test
    void anEntryReadsBack_andIsForgottenWhenItExpires() {
        InMemoryGeminiCacheRegistry registry = new InMemoryGeminiCacheRegistry(10, clock);
        registry.put(entry("cachedContents/a", "key-1", Duration.ofHours(1)));

        assertThat(registry.get("cachedContents/a")).get().extracting(CacheEntry::apiKeyId).isEqualTo("key-1");
        clock.advance(Duration.ofMinutes(59));
        assertThat(registry.get("cachedContents/a")).isPresent();
        clock.advance(Duration.ofMinutes(1));
        assertThat(registry.get("cachedContents/a")).isEmpty();
    }

    @Test
    void aKeyListsOnlyItsOwnEntries() {
        InMemoryGeminiCacheRegistry registry = new InMemoryGeminiCacheRegistry(10, clock);
        registry.put(entry("cachedContents/a", "key-1", Duration.ofHours(1)));
        registry.put(entry("cachedContents/b", "key-2", Duration.ofHours(1)));
        registry.put(entry("cachedContents/c", "key-1", Duration.ofMinutes(5)));

        assertThat(registry.list("key-1")).extracting(CacheEntry::name)
                .containsExactly("cachedContents/a", "cachedContents/c");
        clock.advance(Duration.ofMinutes(10));
        assertThat(registry.list("key-1")).extracting(CacheEntry::name).containsExactly("cachedContents/a");
    }

    @Test
    void aLaterExpiryReplacesTheEntry_andDeleteForgetsIt() {
        InMemoryGeminiCacheRegistry registry = new InMemoryGeminiCacheRegistry(10, clock);
        CacheEntry kept = entry("cachedContents/a", "key-1", Duration.ofMinutes(5));
        registry.put(kept);
        registry.put(kept.withExpiresAt(clock.instant().plus(Duration.ofHours(2))));
        clock.advance(Duration.ofHours(1));
        assertThat(registry.get("cachedContents/a")).isPresent();

        registry.delete("cachedContents/a");
        registry.delete("cachedContents/nothing");
        assertThat(registry.get("cachedContents/a")).isEmpty();
    }

    @Test
    void aFullRegistryRefusesANewEntry_untilOneExpires() {
        InMemoryGeminiCacheRegistry registry = new InMemoryGeminiCacheRegistry(1, clock);
        registry.put(entry("cachedContents/a", "key-1", Duration.ofMinutes(5)));

        assertThatThrownBy(() -> registry.put(entry("cachedContents/b", "key-1", Duration.ofHours(1))))
                .isInstanceOf(GatewayException.class);
        // The same cache may still be updated.
        registry.put(entry("cachedContents/a", "key-1", Duration.ofMinutes(6)));

        clock.advance(Duration.ofMinutes(10));
        registry.put(entry("cachedContents/b", "key-1", Duration.ofHours(1)));
        assertThat(registry.get("cachedContents/b")).isPresent();
    }

    @Test
    void theConfiguredSizeIsRead() {
        GeminiCacheRegistry registry = new GeminiCacheRegistryAutoConfiguration().inMemoryGeminiCacheRegistry(1);
        registry.put(new CacheEntry("cachedContents/a", null, "k", "m", "gemini", Instant.now().plusSeconds(60)));
        assertThatThrownBy(() -> registry.put(
                new CacheEntry("cachedContents/b", null, "k", "m", "gemini", Instant.now().plusSeconds(60))))
                .isInstanceOf(GatewayException.class);
    }

    @Test
    void noRegistryIsRegisteredWhereGeminisApiIsNotServed() {
        // This module's tests have no request path on the class path, as an application that embeds only the
        // engines has none.
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(GeminiCacheRegistryAutoConfiguration.class))
                .run(context -> assertThat(context).doesNotHaveBean(GeminiCacheRegistry.class));
    }
}
