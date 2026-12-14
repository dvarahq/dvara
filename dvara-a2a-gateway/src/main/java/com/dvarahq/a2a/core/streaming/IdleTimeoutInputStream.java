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
package com.dvarahq.a2a.core.streaming;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A peer's response body that is closed once nothing has arrived for the idle timeout.
 *
 * <p>{@code HttpRequest.timeout} covers only the wait for the response headers. After the first bytes, a peer that
 * went quiet left the reading thread blocked for good: the stream summary and hop row were never written and the
 * connection stayed open. A watchdog now closes the body when no byte has been read for the timeout, and interrupts
 * the reading thread if it is still blocked, so the reader sees a truncated stream and the stream ends.
 */
final class IdleTimeoutInputStream extends FilterInputStream {

    private static final Logger log = LoggerFactory.getLogger(IdleTimeoutInputStream.class);

    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "a2a-stream-idle-watchdog");
        t.setDaemon(true);
        return t;
    });

    private final long idleNanos;
    private final ScheduledFuture<?> check;
    private volatile long lastActivity = System.nanoTime();
    private volatile Thread reading;
    private volatile boolean timedOut;

    IdleTimeoutInputStream(InputStream in, Duration idle) {
        super(in);
        this.idleNanos = idle.toNanos();
        long periodMillis = Math.max(50, Math.min(1000, idle.toMillis() / 4));
        this.check = WATCHDOG.scheduleAtFixedRate(this::checkIdle, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
    }

    private void checkIdle() {
        if (timedOut || System.nanoTime() - lastActivity < idleNanos) {
            return;
        }
        timedOut = true;
        log.warn("A2A peer stream sent nothing for {}s; closing it.", TimeUnit.NANOSECONDS.toSeconds(idleNanos));
        if (check != null) {
            check.cancel(false);
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // best-effort
        }
        Thread t = reading;
        if (t != null) {
            t.interrupt();
        }
    }

    @Override
    public int read() throws IOException {
        begin();
        try {
            int b = in.read();
            if (b >= 0) {
                lastActivity = System.nanoTime();
            }
            return b;
        } finally {
            end();
        }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        begin();
        try {
            int n = in.read(b, off, len);
            if (n > 0) {
                lastActivity = System.nanoTime();
            }
            return n;
        } finally {
            end();
        }
    }

    private void begin() throws IOException {
        if (timedOut) {
            throw new IOException("A2A peer stream idle timeout");
        }
        reading = Thread.currentThread();
    }

    private void end() {
        reading = null;
        if (timedOut) {
            // Clear an interrupt the watchdog may have sent, so it does not leak into the rest of the stream's work.
            Thread.interrupted();
        }
    }

    @Override
    public void close() throws IOException {
        check.cancel(false);
        super.close();
    }
}
