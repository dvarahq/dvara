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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The upstream reads of the {@code subscriptions/listen} streams on one pod.
 *
 * <p>A stream that listens for prompt-list, resource-list or resource changes re-reads, as its caller, what
 * {@code prompts/list}, {@code resources/list} or {@code resources/read} would give it, and compares digests. Streams
 * of the same caller (workspace, credential and virtual server) on this pod share each read: at most one read per
 * caller and item per interval, and one at a time, so ten streams of one key cost what one does. Nothing is shared
 * between callers, so one caller's governance never decides what another hears, and nothing is shared between pods.
 *
 * <p>The credential is kept only as part of a SHA-256 digest. A slot nobody has read for four intervals is dropped
 * when a new one is added, so the map holds no more than the open streams watch.
 */
final class McpUpstreamReads {

    /** A digest of what was read, or {@code null} when it could not be read whole; and whether it is served at all. */
    record Result(String digest, boolean offered) {
        static final Result UNKNOWN = new Result(null, false);
    }

    private static final class Slot {
        final ReentrantLock lock = new ReentrantLock();
        volatile long readAt;
        volatile Result result;
    }

    private final ConcurrentHashMap<String, Slot> slots = new ConcurrentHashMap<>();
    private final LongSupplier clock;
    private final AtomicLong reads = new AtomicLong();

    McpUpstreamReads() {
        this(System::nanoTime);
    }

    McpUpstreamReads(LongSupplier clock) {
        this.clock = clock;
    }

    /** The key of one caller: its workspace, and a digest of its credential and virtual server. */
    static String caller(String workspaceId, String credential, String virtualServer) {
        return (workspaceId != null ? workspaceId : "") + '\n'
                + sha256((credential != null ? credential : "") + '\n' + (virtualServer != null ? virtualServer : ""));
    }

    /**
     * The result for {@code caller} and {@code item}: the last read when it is younger than {@code interval}, else a
     * new one. A read that throws is {@link Result#UNKNOWN}.
     */
    Result read(String caller, String item, Duration interval, Supplier<Result> reader) {
        String key = caller + '\n' + item;
        long every = Math.max(1, interval.toNanos());
        Slot slot = slots.get(key);
        if (slot == null) {
            prune(4 * every);
            slot = slots.computeIfAbsent(key, k -> new Slot());
        }
        slot.lock.lock();
        try {
            long now = clock.getAsLong();
            if (slot.result == null || now - slot.readAt >= every) {
                Result result;
                try {
                    result = reader.get();
                } catch (RuntimeException e) {
                    result = Result.UNKNOWN;
                }
                reads.incrementAndGet();
                slot.result = result != null ? result : Result.UNKNOWN;
                slot.readAt = now;
            }
            return slot.result;
        } finally {
            slot.lock.unlock();
        }
    }

    /** Reads made, for tests. */
    long reads() {
        return reads.get();
    }

    /** Slots held, for tests. */
    int size() {
        return slots.size();
    }

    private void prune(long olderThan) {
        long now = clock.getAsLong();
        slots.values().removeIf(s -> s.result != null && !s.lock.isLocked() && now - s.readAt >= olderThan);
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
