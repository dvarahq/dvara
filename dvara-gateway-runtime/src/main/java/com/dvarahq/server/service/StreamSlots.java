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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The streams the gateway has open: how many each workspace may have at once, how long one write to the
 * client may take, and the metrics for both.
 *
 * <p>A streaming endpoint takes a {@link Slot} before it does anything else for the stream, and gets a
 * {@code 429 stream_limit_exceeded} when the workspace already has its most. The slot makes the stream's
 * emitter and runs its emit loop; it is given back when the loop ends, or at once when the stream never
 * started.
 *
 * <p>A client that stops reading fills the connection's buffers, and the next write then waits. When a write
 * has waited longer than the write timeout, the stream is ended: the provider connection is released at once,
 * and the emit loop ends with {@code stream_write_timeout} when the write returns. The thread parked in the
 * write is returned by the servlet container's own socket timeout.
 *
 * <p>Settings: {@code dvara.llm-gateway.streaming.max-concurrent-per-workspace} (default 100; zero or less
 * means no limit), a workspace's own {@value #WORKSPACE_LIMIT_KEY} in its settings, which replaces it for that
 * workspace, and {@code dvara.llm-gateway.streaming.write-timeout-ms} (default 30000; zero or less turns the
 * timeout off).
 */
@Component
public class StreamSlots implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(StreamSlots.class);

    /** A workspace's own limit, a positive whole number, in its settings. */
    public static final String WORKSPACE_LIMIT_KEY = "streams.max-concurrent";
    /** The refusal when a workspace already has its most streams open: a 429. */
    public static final String LIMIT_CODE = "STREAM_LIMIT_EXCEEDED";
    /** The code a stream ends with when one write to its client took longer than the write timeout. */
    public static final String WRITE_TIMEOUT_CODE = "STREAM_WRITE_TIMEOUT";

    /** Why a stream ended, as {@code gateway_streams_closed_total} counts it. */
    public enum CloseReason {
        /** The stream ended as the gateway ended it: whole, or with an error event of its own. */
        COMPLETED,
        /** The stream ended with an error. */
        FAILED,
        /** The client went away. */
        CLIENT_GONE,
        /** The stream reached its lifetime, {@code resilience.timeout.streaming-timeout-ms}. */
        LIFETIME,
        /** One write to the client took longer than the write timeout. */
        WRITE_TIMEOUT,
        /** The request was refused or failed before its stream started. */
        NOT_STARTED;

        String tag() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private static final StreamSlots UNLIMITED = new StreamSlots((ConcurrentStreamLimiter) null, null, null, 0, 0);

    private final ConcurrentStreamLimiter limiter;
    private final WorkspaceRepository workspaces;
    private final MeterRegistry registry;
    private final int defaultLimit;
    private final long writeTimeoutNanos;
    private final Set<Slot> live = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicInteger> active = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sweeper;

    @Autowired
    public StreamSlots(ObjectProvider<ConcurrentStreamLimiter> limiter,
                       ObjectProvider<WorkspaceRepository> workspaces,
                       ObjectProvider<MeterRegistry> registry,
                       @Value("${dvara.llm-gateway.streaming.max-concurrent-per-workspace:100}") int defaultLimit,
                       @Value("${dvara.llm-gateway.streaming.write-timeout-ms:30000}") long writeTimeoutMs) {
        this(limiter.getIfAvailable(), workspaces.getIfAvailable(), registry.getIfAvailable(),
                defaultLimit, writeTimeoutMs);
    }

    /**
     * @param limiter        counts open streams; null means none is limited
     * @param workspaces     reads a workspace's own limit; null means every workspace has the default
     * @param registry       where the metrics go; null means none are kept
     * @param defaultLimit   the most streams a workspace may have open at once; zero or less means no limit
     * @param writeTimeoutMs how long one write to the client may take; zero or less turns the timeout off
     */
    public StreamSlots(ConcurrentStreamLimiter limiter, WorkspaceRepository workspaces, MeterRegistry registry,
                       int defaultLimit, long writeTimeoutMs) {
        this.limiter = limiter;
        this.workspaces = workspaces;
        this.registry = registry;
        this.defaultLimit = defaultLimit;
        this.writeTimeoutNanos = writeTimeoutMs > 0 ? TimeUnit.MILLISECONDS.toNanos(writeTimeoutMs) : 0;
        if (writeTimeoutNanos > 0) {
            long periodMs = Math.clamp(writeTimeoutMs / 4, 50, 1000);
            this.sweeper = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                    .name("dvara-stream-write-timeout").daemon(true).factory());
            this.sweeper.scheduleWithFixedDelay(this::sweep, periodMs, periodMs, TimeUnit.MILLISECONDS);
        } else {
            this.sweeper = null;
        }
    }

    /** No limit, no write timeout and no metrics: for a context that registers no {@code StreamSlots}. */
    public static StreamSlots unlimited() {
        return UNLIMITED;
    }

    /** The bean when there is one, else {@link #unlimited()}. */
    public static StreamSlots of(ObjectProvider<StreamSlots> slots) {
        StreamSlots registered = slots == null ? null : slots.getIfAvailable();
        return registered == null ? UNLIMITED : registered;
    }

    /**
     * Takes a slot for a new stream of the request's workspace.
     *
     * @throws GatewayException {@value #LIMIT_CODE} when the workspace already has its most streams open
     */
    public Slot open(HttpServletRequest request) {
        String workspaceId = (String) request.getAttribute("workspaceId");
        String tag = workspaceId == null || workspaceId.isBlank() ? "unknown" : workspaceId;
        ConcurrentStreamLimiter.Permit permit = null;
        if (limiter != null && workspaceId != null && !workspaceId.isBlank()) {
            int limit = limitFor(workspaceId);
            Optional<ConcurrentStreamLimiter.Permit> taken = limiter.tryAcquire(workspaceId, limit);
            if (taken.isEmpty()) {
                if (registry != null) {
                    Counter.builder("gateway_streams_rejected_total")
                            .description("Streams refused because the workspace had its most open")
                            .tag("workspace", tag)
                            .tag("reason", "concurrent_limit")
                            .register(registry).increment();
                }
                throw new GatewayException(LIMIT_CODE,
                        "This workspace already has " + limit + " streams open, the most it may have at once. "
                                + "Wait for one to finish, then try again.",
                        Map.<String, Object>of("max_concurrent_streams", limit));
            }
            permit = taken.get();
        }
        Slot slot = new Slot(tag, permit);
        AtomicInteger open = activeFor(tag);
        if (open != null) {
            open.incrementAndGet();
        }
        live.add(slot);
        return slot;
    }

    /** The workspace's own limit when it sets a positive whole number, else the default. */
    int limitFor(String workspaceId) {
        if (workspaces == null) {
            return defaultLimit;
        }
        try {
            Object own = workspaces.findById(workspaceId).map(Workspace::governanceSettings)
                    .map(settings -> settings.get(WORKSPACE_LIMIT_KEY)).orElse(null);
            Integer parsed = positiveInt(own);
            if (own != null && parsed == null) {
                log.warn("Ignoring {}={} for workspace {}: not a positive whole number, so the default {} applies",
                        WORKSPACE_LIMIT_KEY, own, workspaceId, defaultLimit);
            }
            return parsed == null ? defaultLimit : parsed;
        } catch (RuntimeException e) {
            log.warn("Could not read the stream limit of workspace {}, so the default {} applies: {}",
                    workspaceId, defaultLimit, e.toString());
            return defaultLimit;
        }
    }

    private static Integer positiveInt(Object value) {
        if (value == null) {
            return null;
        }
        try {
            int parsed = value instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(value).trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    private AtomicInteger activeFor(String workspace) {
        if (registry == null) {
            return null;
        }
        return active.computeIfAbsent(workspace, ws -> {
            AtomicInteger count = new AtomicInteger();
            Gauge.builder("gateway_streams_active", count, AtomicInteger::get)
                    .description("Streams open on this gateway")
                    .tag("workspace", ws)
                    .register(registry);
            return count;
        });
    }

    /** Ends every stream whose current write has waited longer than the write timeout. */
    void sweep() {
        long now = System.nanoTime();
        for (Slot slot : live) {
            try {
                slot.expireWrite(now, writeTimeoutNanos);
            } catch (RuntimeException e) {
                log.warn("Could not end a stream whose write timed out: {}", e.toString());
            }
        }
    }

    @Override
    public void destroy() {
        if (sweeper != null) {
            sweeper.shutdownNow();
        }
    }

    /** One write in progress, by the time it started. */
    private record Write(long startedNanos) {
    }

    /** The state of a stream whose write timed out. */
    private static final Write TIMED_OUT = new Write(0);

    /** One stream's place in its workspace's count, its emitter's write clock, and how it ended. */
    public final class Slot {

        private final String workspace;
        private final ConcurrentStreamLimiter.Permit permit;
        private final AtomicBoolean started = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();
        /** Null while no write is in progress, the write while one is, {@link #TIMED_OUT} once one took too long. */
        private final AtomicReference<Write> write = new AtomicReference<>();
        private volatile Supplier<?> upstream = () -> null;
        private volatile boolean clientGone;
        private volatile boolean lifetimeEnded;
        private volatile boolean failed;

        private Slot(String workspace, ConcurrentStreamLimiter.Permit permit) {
            this.workspace = workspace;
            this.permit = permit;
        }

        /**
         * The stream's emitter. Its writes are timed, and how it ends is the slot's close reason.
         *
         * @param lifetimeMs the stream's lifetime, as {@link SseEmitter#SseEmitter(Long)} takes it
         * @param upstream   the provider stream once it is open, or null before; released when a write times out
         */
        public SseEmitter emitter(long lifetimeMs, Supplier<?> upstream) {
            if (upstream != null) {
                this.upstream = upstream;
            }
            return new TimedEmitter(lifetimeMs);
        }

        /** The emit loop, which gives the slot back when it ends however it ends. */
        public Runnable run(Runnable loop) {
            started.set(true);
            return () -> {
                try {
                    loop.run();
                } finally {
                    close();
                }
            };
        }

        /** Gives the slot back when the stream never started: the request failed before its emit loop ran. */
        public void closeIfNotStarted() {
            if (!started.get()) {
                close();
            }
        }

        /** Whether one write to the client took longer than the write timeout. */
        public boolean writeTimedOut() {
            return write.get() == TIMED_OUT;
        }

        private void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            live.remove(this);
            if (permit != null) {
                permit.release();
            }
            AtomicInteger open = active.get(workspace);
            if (open != null) {
                open.decrementAndGet();
            }
            if (registry != null) {
                Counter.builder("gateway_streams_closed_total")
                        .description("Streams ended, by why they ended")
                        .tag("workspace", workspace)
                        .tag("reason", reason().tag())
                        .register(registry).increment();
            }
        }

        CloseReason reason() {
            if (!started.get()) {
                return CloseReason.NOT_STARTED;
            }
            if (writeTimedOut()) {
                return CloseReason.WRITE_TIMEOUT;
            }
            if (lifetimeEnded) {
                return CloseReason.LIFETIME;
            }
            if (clientGone) {
                return CloseReason.CLIENT_GONE;
            }
            return failed ? CloseReason.FAILED : CloseReason.COMPLETED;
        }

        /** Ends the stream if its current write started longer than {@code timeoutNanos} before {@code now}. */
        void expireWrite(long now, long timeoutNanos) {
            Write current = write.get();
            if (current == null || current == TIMED_OUT || now - current.startedNanos() < timeoutNanos) {
                return;
            }
            if (!write.compareAndSet(current, TIMED_OUT)) {
                return;   // the write finished just now
            }
            log.info("A stream of workspace {} ended: its client read nothing for {} ms", workspace,
                    TimeUnit.NANOSECONDS.toMillis(now - current.startedNanos()));
            // The write holds the emitter's lock, so the emitter cannot be completed from here. Releasing the
            // provider connection is what frees it now; the emit loop ends when the write returns.
            if (upstream.get() instanceof ReleasableUpstream releasable) {
                releasable.releaseTransport();
            }
        }

        private GatewayException timedOut(Throwable cause) {
            return new GatewayException(WRITE_TIMEOUT_CODE,
                    "The client did not read the stream in time, so the stream was ended", cause);
        }

        /** An emitter whose writes the slot times. */
        private final class TimedEmitter extends SseEmitter {

            TimedEmitter(long lifetimeMs) {
                super(lifetimeMs);
                onTimeout(() -> lifetimeEnded = true);
                onError(e -> clientGone = true);
            }

            @Override
            public void send(SseEventBuilder builder) throws IOException {
                Write mine = new Write(System.nanoTime());
                if (!write.compareAndSet(null, mine)) {
                    throw timedOut(null);   // a write timed out before this one
                }
                try {
                    super.send(builder);
                } catch (IOException | RuntimeException e) {
                    if (!write.compareAndSet(mine, null)) {
                        throw timedOut(e);
                    }
                    throw e;
                }
                if (!write.compareAndSet(mine, null)) {
                    throw timedOut(null);
                }
            }

            @Override
            public void completeWithError(Throwable ex) {
                failed = true;
                super.completeWithError(ex);
            }
        }
    }
}
