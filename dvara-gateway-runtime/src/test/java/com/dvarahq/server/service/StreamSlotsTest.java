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
package com.dvarahq.server.service;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ReleasableUpstream;
import com.dvarahq.core.ratelimit.ConcurrentStreamLimiter;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The per-workspace stream limit, the write timeout, and the metrics for both. */
class StreamSlotsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CountingLimiter limiter = new CountingLimiter();
    private StreamSlots slots;

    @AfterEach
    void stop() {
        if (slots != null) {
            slots.destroy();
        }
    }

    @Test
    void aWorkspaceAtItsLimit_isRefusedWithTheLimitCode() {
        slots = new StreamSlots(limiter, null, registry, 2, 0);
        slots.open(request("ws-a"));
        slots.open(request("ws-a"));

        assertThatThrownBy(() -> slots.open(request("ws-a")))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(StreamSlots.LIMIT_CODE);
                    assertThat(e.getDetails()).containsEntry("max_concurrent_streams", 2);
                });
        assertThat(registry.counter("gateway_streams_rejected_total",
                "workspace", "ws-a", "reason", "concurrent_limit").count()).isEqualTo(1);
        // Another workspace has its own count.
        slots.open(request("ws-b"));
    }

    @Test
    void aStreamThatEnds_givesItsSlotBack() {
        slots = new StreamSlots(limiter, null, registry, 1, 0);
        StreamSlots.Slot slot = slots.open(request("ws-a"));
        assertThat(registry.get("gateway_streams_active").tag("workspace", "ws-a").gauge().value()).isEqualTo(1);

        slot.emitter(1000, null);
        slot.run(() -> { }).run();

        assertThat(limiter.openStreams("ws-a")).isZero();
        assertThat(registry.get("gateway_streams_active").tag("workspace", "ws-a").gauge().value()).isZero();
        assertThat(registry.counter("gateway_streams_closed_total", "workspace", "ws-a", "reason", "completed")
                .count()).isEqualTo(1);
        slots.open(request("ws-a"));
    }

    @Test
    void aStreamThatNeverStarted_givesItsSlotBack_once() {
        slots = new StreamSlots(limiter, null, registry, 1, 0);
        StreamSlots.Slot slot = slots.open(request("ws-a"));

        slot.closeIfNotStarted();
        slot.closeIfNotStarted();

        assertThat(limiter.openStreams("ws-a")).isZero();
        assertThat(registry.counter("gateway_streams_closed_total", "workspace", "ws-a", "reason", "not_started")
                .count()).isEqualTo(1);
    }

    @Test
    void aStartedStream_isNotGivenBackBeforeItsLoopEnds() {
        slots = new StreamSlots(limiter, null, registry, 1, 0);
        StreamSlots.Slot slot = slots.open(request("ws-a"));
        Runnable loop = slot.run(() -> { });

        slot.closeIfNotStarted();
        assertThat(limiter.openStreams("ws-a")).isEqualTo(1);

        loop.run();
        assertThat(limiter.openStreams("ws-a")).isZero();
    }

    @Test
    void aWorkspacesOwnLimit_replacesTheDefault() {
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(workspace("ws-a", 5)));
        when(workspaces.findById("ws-b")).thenReturn(Optional.of(workspace("ws-b", "lots")));
        when(workspaces.findById("ws-c")).thenReturn(Optional.empty());
        slots = new StreamSlots(limiter, workspaces, registry, 2, 0);

        assertThat(slots.limitFor("ws-a")).isEqualTo(5);
        assertThat(slots.limitFor("ws-b")).as("not a whole number: the default").isEqualTo(2);
        assertThat(slots.limitFor("ws-c")).isEqualTo(2);
    }

    @Test
    void noLimit_stillCountsTheStreams() {
        slots = new StreamSlots(limiter, null, registry, 0, 0);
        for (int i = 0; i < 50; i++) {
            slots.open(request("ws-a"));
        }
        assertThat(limiter.openStreams("ws-a")).isEqualTo(50);
    }

    @Test
    void unlimited_neverRefuses() {
        StreamSlots none = StreamSlots.unlimited();
        for (int i = 0; i < 1000; i++) {
            none.open(request("ws-a"));
        }
    }

    @Test
    void aWriteTheClientDoesNotTake_endsTheStream_andReleasesTheProvider() throws Exception {
        slots = new StreamSlots(limiter, null, registry, 1, 100);
        StreamSlots.Slot slot = slots.open(request("ws-a"));
        Provider provider = new Provider();
        SseEmitter emitter = slot.emitter(60_000, () -> provider);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch clientReads = new CountDownLatch(1);
        CompletableFuture<Void> loop = new CompletableFuture<>();

        Thread.startVirtualThread(slot.run(() -> {
            try {
                emitter.send(new StalledEvent(writing, clientReads));
                loop.complete(null);
            } catch (Throwable e) {
                loop.completeExceptionally(e);
            }
        }));

        assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!provider.released.get() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(provider.released).as("the provider connection is released while the write still waits").isTrue();
        assertThat(slot.writeTimedOut()).isTrue();

        clientReads.countDown();   // the write returns at last
        assertThatThrownBy(() -> loop.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause().isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.getCode()).isEqualTo(StreamSlots.WRITE_TIMEOUT_CODE));
        assertThatThrownBy(() -> emitter.send(SseEmitter.event().data("late")))
                .as("nothing more is written").isInstanceOf(GatewayException.class);

        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (limiter.openStreams("ws-a") > 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(limiter.openStreams("ws-a")).isZero();
        assertThat(registry.counter("gateway_streams_closed_total", "workspace", "ws-a", "reason", "write_timeout")
                .count()).isEqualTo(1);
    }

    @Test
    void aWriteThatFinishesInTime_endsNothing() throws Exception {
        slots = new StreamSlots(limiter, null, registry, 1, 100);
        StreamSlots.Slot slot = slots.open(request("ws-a"));
        Provider provider = new Provider();
        SseEmitter emitter = slot.emitter(60_000, () -> provider);

        for (int i = 0; i < 5; i++) {
            emitter.send(SseEmitter.event().data("chunk " + i));
            Thread.sleep(40);   // idle between writes is not a write that waits
        }
        slots.sweep();

        assertThat(slot.writeTimedOut()).isFalse();
        assertThat(provider.released).isFalse();
    }

    // -------------------------------------------------------------------------

    private static MockHttpServletRequest request(String workspaceId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("workspaceId", workspaceId);
        return request;
    }

    private static Workspace workspace(String id, Object limit) {
        Workspace workspace = new Workspace();
        workspace.setId(id);
        workspace.setMetadata(Map.of(StreamSlots.WORKSPACE_LIMIT_KEY, limit));
        return workspace;
    }

    /** Counts per workspace, as the in-process limiter does. */
    static final class CountingLimiter implements ConcurrentStreamLimiter {
        private final Map<String, AtomicInteger> open = new ConcurrentHashMap<>();

        @Override
        public Optional<Permit> tryAcquire(String workspaceId, int limit) {
            AtomicInteger count = open.computeIfAbsent(workspaceId, id -> new AtomicInteger());
            synchronized (count) {
                if (limit > 0 && count.get() >= limit) {
                    return Optional.empty();
                }
                count.incrementAndGet();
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

    static final class Provider implements ReleasableUpstream {
        final AtomicBoolean released = new AtomicBoolean();

        @Override
        public void releaseTransport() {
            released.set(true);
        }
    }

    /** An event whose write waits until the client reads, as a write into a full connection does. */
    record StalledEvent(CountDownLatch writing, CountDownLatch clientReads) implements SseEmitter.SseEventBuilder {
        @Override public SseEmitter.SseEventBuilder comment(String comment) { return this; }
        @Override public SseEmitter.SseEventBuilder name(String eventName) { return this; }
        @Override public SseEmitter.SseEventBuilder id(String id) { return this; }
        @Override public SseEmitter.SseEventBuilder reconnectTime(long reconnectTimeMillis) { return this; }
        @Override public SseEmitter.SseEventBuilder data(Object object) { return this; }
        @Override public SseEmitter.SseEventBuilder data(Object object, org.springframework.http.MediaType mediaType) {
            return this;
        }

        @Override
        public Set<ResponseBodyEmitter.DataWithMediaType> build() {
            writing.countDown();
            try {
                clientReads.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Set.of(new ResponseBodyEmitter.DataWithMediaType("data:x\n\n", null));
        }
    }
}
