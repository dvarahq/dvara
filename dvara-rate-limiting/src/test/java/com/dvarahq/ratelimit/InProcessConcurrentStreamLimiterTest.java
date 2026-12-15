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
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Open streams per workspace, counted in this process, and which limiter a context ends up with. */
class InProcessConcurrentStreamLimiterTest {

    private final InProcessConcurrentStreamLimiter limiter = new InProcessConcurrentStreamLimiter();

    @Test
    void admitsUpToTheLimit_thenRefuses() {
        assertThat(limiter.tryAcquire("ws", 2)).isPresent();
        assertThat(limiter.tryAcquire("ws", 2)).isPresent();
        assertThat(limiter.tryAcquire("ws", 2)).isEmpty();
        assertThat(limiter.openStreams("ws")).isEqualTo(2);
        assertThat(limiter.tryAcquire("other", 2)).as("each workspace has its own count").isPresent();
    }

    @Test
    void aReleasedSlot_admitsAnother_andASecondReleaseDoesNothing() {
        ConcurrentStreamLimiter.Permit permit = limiter.tryAcquire("ws", 1).orElseThrow();
        assertThat(limiter.tryAcquire("ws", 1)).isEmpty();

        permit.release();
        permit.release();

        assertThat(limiter.openStreams("ws")).isZero();
        assertThat(limiter.tryAcquire("ws", 1)).isPresent();
        assertThat(limiter.tryAcquire("ws", 1)).isEmpty();
    }

    @Test
    void noLimit_admitsEvery_andCountsEvery() {
        for (int i = 0; i < 100; i++) {
            assertThat(limiter.tryAcquire("ws", 0)).isPresent();
        }
        assertThat(limiter.openStreams("ws")).isEqualTo(100);
        assertThat(limiter.openStreams("never-seen")).isZero();
    }

    @Test
    void manyAtOnce_neverAdmitMoreThanTheLimit() throws Exception {
        int limit = 5;
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            tasks.add(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                Optional<ConcurrentStreamLimiter.Permit> permit = limiter.tryAcquire("ws", limit);
                permit.ifPresent(p -> admitted.incrementAndGet());
            });
        }
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            tasks.forEach(pool::submit);
            go.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(admitted.get()).isEqualTo(limit);
        assertThat(limiter.openStreams("ws")).isEqualTo(limit);
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(InProcessRateLimiterAutoConfiguration.class));

    @Test
    void withNothingElsePresent_theInProcessLimiterIsUsed() {
        runner.run(context -> assertThat(context.getBean(ConcurrentStreamLimiter.class))
                .isInstanceOf(InProcessConcurrentStreamLimiter.class));
    }

    @Test
    void anotherLimiter_replacesTheInProcessOne() {
        runner.withUserConfiguration(SharedLimiter.class).run(context ->
                assertThat(context.getBeansOfType(ConcurrentStreamLimiter.class))
                        .hasSize(1)
                        .allSatisfy((name, bean) -> assertThat(bean).isNotInstanceOf(InProcessConcurrentStreamLimiter.class)));
    }

    @Configuration(proxyBeanMethods = false)
    static class SharedLimiter {
        @Bean
        ConcurrentStreamLimiter sharedStreamLimiter() {
            return new ConcurrentStreamLimiter() {
                @Override
                public Optional<Permit> tryAcquire(String workspaceId, int limit) {
                    return Optional.of(() -> { });
                }

                @Override
                public int openStreams(String workspaceId) {
                    return 0;
                }
            };
        }
    }
}
