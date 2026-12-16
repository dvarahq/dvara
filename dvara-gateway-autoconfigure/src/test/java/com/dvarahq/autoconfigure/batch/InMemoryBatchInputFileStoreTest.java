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
package com.dvarahq.autoconfigure.batch;

import com.dvarahq.core.batch.BatchInputFileStore;
import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryBatchInputFileStoreTest {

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

    private InMemoryBatchInputFileStore store(long maxFile, long maxTotal) {
        return new InMemoryBatchInputFileStore(maxFile, maxTotal, Duration.ofHours(24), clock);
    }

    private static byte[] bytes(int n) {
        return "x".repeat(n).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aKeptFileReadsBackWithItsExpiry() {
        InMemoryBatchInputFileStore store = store(100, 1000);
        BatchInputFileStore.StoredFile kept = store.put("f1", "ws-1", "in.jsonl", bytes(10));

        assertThat(kept.expiresAt()).isEqualTo(kept.createdAt().plus(Duration.ofHours(24)));
        Optional<BatchInputFileStore.StoredFile> read = store.get("f1");
        assertThat(read).isPresent();
        assertThat(read.get().content()).isEqualTo(bytes(10));
        assertThat(read.get().workspaceId()).isEqualTo("ws-1");
        assertThat(read.get().filename()).isEqualTo("in.jsonl");
    }

    @Test
    void aFileIsForgottenWhenItExpires() {
        InMemoryBatchInputFileStore store = store(100, 1000);
        store.put("f1", null, "in.jsonl", bytes(10));

        clock.advance(Duration.ofHours(23));
        assertThat(store.get("f1")).isPresent();
        clock.advance(Duration.ofHours(1));
        assertThat(store.get("f1")).isEmpty();
    }

    @Test
    void aFileOverTheLimitIsRefusedWithAClearError() {
        InMemoryBatchInputFileStore store = store(100, 1000);

        assertThatThrownBy(() -> store.put("f1", null, "in.jsonl", bytes(101)))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("INPUT_TOO_LARGE"))
                .hasMessageContaining("101 bytes")
                .hasMessageContaining("up to 100 bytes");
        assertThat(store.get("f1")).isEmpty();
    }

    @Test
    void theStoreRefusesAFileThatWouldTakeItOverItsTotal_andMakesRoomAsFilesExpireOrGo() {
        InMemoryBatchInputFileStore store = store(100, 150);
        store.put("f1", null, "a.jsonl", bytes(100));

        assertThatThrownBy(() -> store.put("f2", null, "b.jsonl", bytes(60)))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("INPUT_TOO_LARGE"));

        store.delete("f1");
        store.put("f2", null, "b.jsonl", bytes(60));
        store.put("f3", null, "c.jsonl", bytes(90));
        assertThatThrownBy(() -> store.put("f4", null, "d.jsonl", bytes(10)))
                .isInstanceOf(GatewayException.class);

        clock.advance(Duration.ofHours(25));
        store.put("f4", null, "d.jsonl", bytes(100));
        assertThat(store.get("f4")).isPresent();
    }

    @Test
    void deletingAFileThatIsNotThereDoesNothing() {
        InMemoryBatchInputFileStore store = store(100, 1000);
        store.delete("nothing");
        assertThat(store.get("nothing")).isEmpty();
    }

    @Test
    void theAutoConfigurationRegistersTheStoreWithTheConfiguredLimits() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(BatchInputFileStoreAutoConfiguration.class))
                .withPropertyValues("dvara.llm-gateway.batch.input-files.max-file-size=10B")
                .run(context -> {
                    BatchInputFileStore store = context.getBean(BatchInputFileStore.class);
                    assertThat(store).isInstanceOf(InMemoryBatchInputFileStore.class);
                    assertThatThrownBy(() -> store.put("f", null, "a", bytes(11)))
                            .isInstanceOf(GatewayException.class);
                    assertThat(store.put("f", null, "a", bytes(10)).expiresAt())
                            .isAfter(Instant.now().plus(Duration.ofHours(23)));
                });
    }

    @Test
    void anotherStoreWins() {
        BatchInputFileStore own = new InMemoryBatchInputFileStore(1, 1, Duration.ofMinutes(1));
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(BatchInputFileStoreAutoConfiguration.class))
                .withBean(BatchInputFileStore.class, () -> own)
                .run(context -> assertThat(context.getBean(BatchInputFileStore.class)).isSameAs(own));
    }
}
