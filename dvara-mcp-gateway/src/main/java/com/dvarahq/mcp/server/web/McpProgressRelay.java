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
package com.dvarahq.mcp.server.web;

import com.dvarahq.gateway.core.mcp.McpProgressListener;
import io.micrometer.core.instrument.MeterRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * The progress a caller of {@code /mcp} asked for, for one {@code tools/call}.
 *
 * <p>A caller asks with a {@code progressToken} in {@code _meta}; the servlet then answers as an event stream and gives
 * the handler a way to send notifications on it. Two things are reported on that stream, both through this class:
 * the gateway's own "held for approval" progress, and the progress the upstream server sends for the call.
 * The connector sends the server a token of its own and hands each notification for it here.
 *
 * <p>What the caller gets, on every revision the gateway serves:
 * <ul>
 *   <li>Its own token. The server never sees it, and never learns another call's.</li>
 *   <li>A {@code progress} that increases with each notification, as MCP requires. A server value that does not
 *       increase is dropped. After an approval hold the server's values are counted on from the hold's last one, so
 *       the caller's values still increase ({@code total} moves with them).</li>
 *   <li>At most one server notification each {@link #MIN_INTERVAL}. Between two, only the latest is kept and sent at
 *       the end of the interval: MCP says both sides "SHOULD implement rate limiting to prevent flooding".</li>
 *   <li>The server's {@code message} cut to {@link #MAX_MESSAGE_CHARS} characters and screened as a tool result is
 *       (the injection filter sets the screen); the server's {@code _meta} is not passed on.</li>
 *   <li>Nothing after {@link #close()}, which the handler calls before it returns the answer: "Progress notifications
 *       MUST stop after completion". A value still waiting for its interval is dropped then.</li>
 * </ul>
 * Each outcome is counted in {@value #METRIC}.
 */
public final class McpProgressRelay implements McpProgressListener, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(McpProgressRelay.class);

    /** The least time between two server notifications passed to the caller. */
    public static final Duration MIN_INTERVAL = Duration.ofMillis(100);

    /** The longest server {@code message} passed on, in characters; the rest is cut. */
    public static final int MAX_MESSAGE_CHARS = 1000;

    /** Server progress notifications, by {@code outcome}: {@code relayed}, {@code coalesced}, {@code dropped}. */
    public static final String METRIC = "mcp_progress_notifications_total";

    /** Only wakes a flush; the flush itself runs on a virtual thread, so a slow screen holds up no other call. */
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "mcp-progress-timer");
        thread.setDaemon(true);
        return thread;
    });

    private record Pending(double progress, Double total, String message) {
    }

    private final Object token;
    private final Consumer<McpSchema.JSONRPCNotification> notify;
    private final MeterRegistry meters;
    private final long intervalNanos;
    private volatile UnaryOperator<String> screen;

    /** Guards {@link #closed}, {@link #last} and {@link #base}, and every write to the caller. */
    private final Object emitLock = new Object();
    private volatile boolean closed;
    private double last = Double.NEGATIVE_INFINITY;
    private Double base;

    /** Guarded by {@code this}: the server's latest value not yet sent, and whether a flush is due. */
    private Pending pending;
    private boolean scheduled;
    private long lastSentNanos;
    private boolean sentAny;

    McpProgressRelay(Object token, Consumer<McpSchema.JSONRPCNotification> notify, MeterRegistry meters,
                     Duration interval) {
        this.token = token;
        this.notify = notify;
        this.meters = meters;
        this.intervalNanos = interval.toNanos();
    }

    /**
     * The relay for one call, or {@code null} when the caller sent no {@code progressToken} or its answer cannot carry
     * a notification. Then nothing is reported and the server is asked for no progress.
     */
    @SuppressWarnings("unchecked")
    static McpProgressRelay forCall(McpTransportContext context, McpSchema.CallToolRequest call, MeterRegistry meters) {
        Object token = call.meta() != null ? call.meta().get("progressToken") : null;
        if (token == null || !(context.get(DvaraNativeMcpHandler.NOTIFY_KEY) instanceof Consumer<?> sink)) {
            return null;
        }
        return new McpProgressRelay(token, (Consumer<McpSchema.JSONRPCNotification>) sink, meters, MIN_INTERVAL);
    }

    /** How the server's messages are screened; read when each one is sent. */
    void screen(UnaryOperator<String> screen) {
        this.screen = screen;
    }

    /**
     * The call is held for approval. {@code progress} is the seconds held so far and {@code total} the seconds
     * until the approval expires, the approval id and its expiry in the message and in {@code _meta}.
     */
    void held(String approvalId, Instant expiresAt, Duration waited) {
        synchronized (emitLock) {
            if (closed) {
                return;
            }
            // progress must increase with each notification, so a second one in the same second counts one more.
            double progress = last == Double.NEGATIVE_INFINITY ? Math.max(0, waited.toSeconds())
                    : Math.max(last + 1, waited.toSeconds());
            double total = progress + Math.max(0, Duration.between(Instant.now(), expiresAt).toSeconds());
            last = progress;
            send(new McpSchema.ProgressNotification(token, progress, total,
                    "Held for approval " + approvalId + " until " + expiresAt,
                    Map.of("dvara/approval_id", approvalId, "dvara/expires_at", expiresAt.toString())));
        }
    }

    /** One notification from the upstream server; sent now, or kept until the interval since the last one ends. */
    @Override
    public void onProgress(double progress, Double total, String message) {
        if (closed || Double.isNaN(progress) || Double.isInfinite(progress)) {
            count("dropped");
            return;
        }
        long delay;
        synchronized (this) {
            if (pending != null) {
                count("coalesced");
            }
            pending = new Pending(progress, total != null && Double.isFinite(total) ? total : null, message);
            if (scheduled) {
                return;
            }
            scheduled = true;
            delay = sentAny ? Math.max(0, lastSentNanos + intervalNanos - System.nanoTime()) : 0;
        }
        schedule(delay);
    }

    private void schedule(long delayNanos) {
        try {
            TIMER.schedule(() -> Thread.ofVirtual().name("mcp-progress").start(this::flush), delayNanos,
                    TimeUnit.NANOSECONDS);
        } catch (RuntimeException e) {
            log.debug("Could not schedule an MCP progress notification: {}", e.toString());
        }
    }

    private void flush() {
        Pending next;
        synchronized (this) {
            next = pending;
            pending = null;
            if (next == null || closed) {
                scheduled = false;
                return;
            }
        }
        // Screened outside every lock: a scan may take time, and the server keeps sending meanwhile.
        String message = screened(cut(next.message()));
        synchronized (emitLock) {
            if (closed) {
                count("dropped");
            } else {
                if (base == null) {
                    // The server's first value: after a hold, count on from the hold's last value.
                    base = last == Double.NEGATIVE_INFINITY ? 0 : last + 1;
                }
                double progress = base + next.progress();
                if (progress > last) {
                    last = progress;
                    send(new McpSchema.ProgressNotification(token, progress,
                            next.total() != null ? base + next.total() : null, message, null));
                    count("relayed");
                } else {
                    count("dropped");
                }
            }
        }
        boolean more;
        synchronized (this) {
            lastSentNanos = System.nanoTime();
            sentAny = true;
            more = pending != null && !closed;
            scheduled = more;
        }
        if (more) {
            schedule(intervalNanos);
        }
    }

    private String screened(String message) {
        UnaryOperator<String> s = screen;
        if (message == null || s == null) {
            return message;
        }
        try {
            return s.apply(message);
        } catch (RuntimeException e) {
            // A screen that could not run passes nothing on.
            log.debug("Could not screen an MCP progress message: {}", e.toString());
            return null;
        }
    }

    static String cut(String message) {
        return message == null || message.length() <= MAX_MESSAGE_CHARS ? message
                : message.substring(0, MAX_MESSAGE_CHARS);
    }

    /** Must hold {@link #emitLock}. */
    private void send(McpSchema.ProgressNotification progress) {
        try {
            notify.accept(new McpSchema.JSONRPCNotification(McpSchema.JSONRPC_VERSION,
                    McpSchema.METHOD_NOTIFICATION_PROGRESS, progress));
        } catch (RuntimeException e) {
            log.debug("Could not send an MCP progress notification: {}", e.toString());
        }
    }

    private void count(String outcome) {
        if (meters != null) {
            meters.counter(METRIC, "outcome", outcome).increment();
        }
    }

    /** The call is answered: nothing more is sent, and a value still waiting is dropped. */
    @Override
    public void close() {
        synchronized (emitLock) {
            closed = true;
        }
        synchronized (this) {
            if (pending != null) {
                count("dropped");
                pending = null;
            }
        }
    }
}
