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

import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.Closeable;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Lazy SSE parser over a peer's
 * {@code text/event-stream}: accumulates consecutive {@code data:} lines into one {@link A2aStreamEvent},
 * delimited by a blank line; {@code event:}/{@code id:}/comment lines are ignored. {@link #close()}
 * releases the underlying reader (and thus the peer HTTP connection) — the guard/controller call it in
 * a {@code finally} so an interrupted stream never leaks the connection.
 */
public final class A2aSseEventReader implements Iterator<A2aStreamEvent>, Closeable, A2aUpstreamOutcome {

    private static final Logger log = LoggerFactory.getLogger(A2aSseEventReader.class);

    private final BufferedReader reader;
    private A2aStreamEvent nextEvent;
    private boolean done;
    private boolean readError;
    private boolean overLimit;

    public A2aSseEventReader(BufferedReader reader) {
        this.reader = reader;
    }

    @Override
    public boolean hasNext() {
        if (nextEvent != null) {
            return true;
        }
        if (done) {
            return false;
        }
        nextEvent = readEvent();
        if (nextEvent == null) {
            done = true;
            close();
            return false;
        }
        return true;
    }

    @Override
    public A2aStreamEvent next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        A2aStreamEvent e = nextEvent;
        nextEvent = null;
        return e;
    }

    /** True when the peer stream ended on a read error rather than a clean EOF (truncated stream). */
    boolean hadReadError() {
        return readError;
    }

    /** True when the stream was cut at the plane's response limit. */
    private boolean tooLarge;

    /**
     * Why the peer's stream ended early, once it has: {@code A2A_RESPONSE_TOO_LARGE} when it was cut at the plane's
     * response limit, {@code A2A_UPSTREAM_TRUNCATED} for any other read error; null for a clean end.
     */
    @Override
    public String failureCode() {
        if (tooLarge) {
            return com.dvarahq.a2a.core.upstream.A2aUpstreamConnector.RESPONSE_TOO_LARGE;
        }
        return readError ? "A2A_UPSTREAM_TRUNCATED" : null;
    }

    /**
     * Ceiling on a SINGLE event, enforced while it is being read.
     *
     * <p>The guard downstream bounds how much it HOLDS, and that bound is checked after an event has
     * been fully read and parsed. So one event was still unbounded here: a peer sending an enormous
     * {@code data:} body — or simply never sending the blank line that terminates it — grew this
     * buffer and was then handed to Jackson, both before any limit applied.</p>
     *
     * <p>Far above any real A2A event, and far below the held-bytes cap, so a stream reaches the
     * downstream bound by sending many events rather than by one event never ending.</p>
     */
    private static final int MAX_EVENT_CHARS = 1_000_000;

    /**
     * Reads one line, refusing to grow past the event budget WHILE reading.
     *
     * <p>{@code BufferedReader.readLine()} returns only once it has found a newline, so checking the
     * length after it returns is a check performed on an allocation that has already happened. A peer
     * that never sends a newline forced the whole stream into one String before any limit applied —
     * the limit bounded what was kept, not what was read.</p>
     *
     * <p>Returns the line, or null at EOF or once the budget is spent; {@code overLimit} distinguishes
     * the two.</p>
     */
    private String readBoundedLine(int alreadyHeld) throws java.io.IOException {
        StringBuilder line = new StringBuilder();
        int budget = MAX_EVENT_CHARS - alreadyHeld;
        int c;
        while ((c = reader.read()) != -1) {
            if (c == '\n') {
                return line.toString();
            }
            if (c == '\r') {
                continue; // CRLF — the terminator is the newline
            }
            if (line.length() >= budget) {
                log.warn("A2A peer sent a single SSE event larger than {} characters without ending "
                        + "it; the stream is being cut rather than buffered further.", MAX_EVENT_CHARS);
                overLimit = true;
                readError = true;
                return null;
            }
            line.append((char) c);
        }
        return line.isEmpty() ? null : line.toString();
    }

    private A2aStreamEvent readEvent() {
        StringBuilder data = new StringBuilder();
        try {
            String line;
            while ((line = readBoundedLine(data.length())) != null) {
                if (overLimit) {
                    return null;
                }
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        return A2aStreamEvent.of(data.toString());
                    }
                    continue; // stray blank line between events
                }
                if (line.startsWith("data:")) {
                    String chunk = line.substring(5);
                    if (chunk.startsWith(" ")) {
                        chunk = chunk.substring(1);
                    }
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(chunk);
                }
                // event: / id: / :comment lines are ignored in v1
            }
            // EOF — flush any trailing data not terminated by a blank line.
            return !data.isEmpty() ? A2aStreamEvent.of(data.toString()) : null;
        } catch (com.dvarahq.gateway.core.net.ResponseTooLargeException e) {
            log.warn("A2A peer stream cut at the gateway's limit of {} bytes", e.limitBytes());
            readError = true;
            tooLarge = true;
            // What was read before the limit is not an event the peer finished; nothing of it is passed on.
            return null;
        } catch (Exception e) {
            log.warn("A2A upstream stream read ended (truncated): {}", e.getMessage());
            readError = true;
            // Flush whatever was buffered before the error, else signal EOF.
            return !data.isEmpty() ? A2aStreamEvent.of(data.toString()) : null;
        }
    }

    @Override
    public void close() {
        try {
            reader.close();
        } catch (Exception ignored) {
            // best-effort
        }
    }
}
