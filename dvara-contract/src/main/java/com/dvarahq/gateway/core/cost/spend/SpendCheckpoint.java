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
package com.dvarahq.gateway.core.cost.spend;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * A cluster-view spend snapshot written to the pod's local store, and read back on cold start.
 *
 * <p><b>The interval is the whole exposure.</b> D1 put it at 10 s and chose fail-open: after a
 * cluster-wide loss of the embedded cluster, a pod re-seeds from its last checkpoint and under-counts by exactly
 * what the fleet spent since that checkpoint. Overspend is bounded by <em>checkpoint age × burn
 * rate</em>, not by outage duration — a workspace would have to sustain $1/second at the moment of the
 * restart to overshoot a cap by $10. That is cheaper than refusing production traffic for capped,
 * paying workspaces during an incident they did not cause.
 *
 * <p>Encoded as plain lines rather than JSON: it is written every ten seconds for the life of the
 * pod, it is read exactly once, and it has no schema worth evolving. One line of header, one line per
 * cell, sorted so two pods holding the same cluster view produce identical bytes and a diff of two
 * checkpoints is readable.
 */
public record SpendCheckpoint(Instant takenAt, Map<String, Long> buckets) {

    private static final String HEADER = "dvara-spend-checkpoint/1";

    public static SpendCheckpoint of(Instant takenAt, Map<String, Long> buckets) {
        return new SpendCheckpoint(takenAt, new TreeMap<>(buckets));
    }

    public Duration age(Instant now) {
        return Duration.between(takenAt, now);
    }

    public byte[] encode() {
        StringBuilder sb = new StringBuilder(HEADER).append('\n').append(takenAt).append('\n');
        new TreeMap<>(buckets).forEach((k, v) -> sb.append(k).append('\t').append(v).append('\n'));
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Decodes a checkpoint, or returns {@code null} if the bytes are not one.
     *
     * <p>Null rather than an exception, and malformed cells are skipped rather than failing the whole
     * read: a corrupt checkpoint must degrade a pod to zero-seeding — which is a posture the design
     * already accounts for and audits — not stop it from starting. A budget counter is not worth a
     * boot loop.
     */
    public static SpendCheckpoint decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n");
        if (lines.length < 2 || !HEADER.equals(lines[0])) {
            return null;
        }
        Instant takenAt;
        try {
            takenAt = Instant.parse(lines[1]);
        } catch (RuntimeException e) {
            return null;
        }
        Map<String, Long> buckets = new LinkedHashMap<>();
        for (int i = 2; i < lines.length; i++) {
            int tab = lines[i].lastIndexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String key = lines[i].substring(0, tab);
            if (SpendBucket.parse(key) == null) {
                continue;
            }
            try {
                buckets.put(key, Long.parseLong(lines[i].substring(tab + 1)));
            } catch (NumberFormatException ignored) {
                // Skip the cell, keep the checkpoint.
            }
        }
        return new SpendCheckpoint(takenAt, buckets);
    }
}