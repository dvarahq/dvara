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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The parts of each A2A task's stream this pod has metered, so a resume is metered and summarised as a continuation
 * of its task, not as a new hop.
 *
 * <p>A caller whose stream drops resumes the task with {@code tasks/resubscribe}. Each connection writes its own
 * {@code A2A_STREAM_SUMMARY}, and the hop cap counted each resume as a new hop: a task that dropped twice used three
 * hops of the workspace's quota. This ledger records every metered part of a task, so a resume of a task this pod
 * has seen is not counted against the cap again, and its summary names the earlier summaries and carries totals for
 * the whole task. Earlier summaries are never rewritten; the audit chain stays append-only.
 *
 * <p><b>Keyed by workspace, agent and task</b>, like {@link A2aStreamCarry}. <b>Held in this pod's memory</b>: a
 * resume that lands on another pod finds nothing, is metered as before, and its summary says the continuation is
 * unknown. Bounded to {@link #MAX_TASKS} tasks, least recently used first out; a task not touched for {@link #TTL}
 * is forgotten.
 */
public final class A2aTaskStreamLedger {

    /** Tasks kept at once; the least recently used is dropped first. */
    static final int MAX_TASKS = 10_000;

    /** Summary ids kept per task, newest last; older ones are dropped, the totals still count them. */
    static final int MAX_SUMMARY_IDS = 100;

    /** How long after its last part a task is still known. */
    static final Duration TTL = Duration.ofHours(24);

    /** One metered part: a connection's summary and what it carried. */
    public record Part(String summaryEventId, int eventCount, long responseBytes, int piiEntityCount,
                       int piiEnforcedGroupCount, boolean blocked) {
    }

    /** What a task's parts add up to. {@code summaryEventIds} are the parts' summaries, oldest first. */
    public record Totals(int parts, List<String> summaryEventIds, long eventCount, long responseBytes,
                         long piiEntityCount, long piiEnforcedGroupCount, boolean blocked) {

        static final Totals NONE = new Totals(0, List.of(), 0, 0, 0, 0, false);

        Totals plus(Part part) {
            List<String> ids = new ArrayList<>(summaryEventIds);
            if (part.summaryEventId() != null) {
                ids.add(part.summaryEventId());
            }
            if (ids.size() > MAX_SUMMARY_IDS) {
                ids = ids.subList(ids.size() - MAX_SUMMARY_IDS, ids.size());
            }
            return new Totals(parts + 1, List.copyOf(ids), eventCount + part.eventCount(),
                    responseBytes + part.responseBytes(), piiEntityCount + part.piiEntityCount(),
                    piiEnforcedGroupCount + part.piiEnforcedGroupCount(), blocked || part.blocked());
        }
    }

    private record Kept(Totals totals, Instant at) {
    }

    private final Clock clock;
    private final Map<String, Kept> tasks = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Kept> eldest) {
            return size() > MAX_TASKS;
        }
    };

    public A2aTaskStreamLedger() {
        this(Clock.systemUTC());
    }

    A2aTaskStreamLedger(Clock clock) {
        this.clock = clock;
    }

    /** What the task's earlier parts add up to, or empty when this pod has metered none of it (or forgot it). */
    public synchronized Optional<Totals> find(String workspaceId, String agentId, String taskId) {
        if (taskId == null) {
            return Optional.empty();
        }
        String key = key(workspaceId, agentId, taskId);
        Kept kept = tasks.get(key);
        if (kept == null) {
            return Optional.empty();
        }
        if (kept.at().plus(TTL).isBefore(clock.instant())) {
            tasks.remove(key);
            return Optional.empty();
        }
        return Optional.of(kept.totals());
    }

    /**
     * Marks a task as metered on this pod before its first part ends, so a resume that arrives while that stream is
     * still open is a continuation too. Leaves a task already known as it is.
     */
    public synchronized void open(String workspaceId, String agentId, String taskId) {
        if (taskId == null) {
            return;
        }
        tasks.computeIfAbsent(key(workspaceId, agentId, taskId), k -> new Kept(Totals.NONE, clock.instant()));
    }

    /** Adds a metered part and returns the task's totals with it. Null task: nothing is kept. */
    public synchronized Totals record(String workspaceId, String agentId, String taskId, Part part) {
        if (taskId == null) {
            return Totals.NONE.plus(part);
        }
        String key = key(workspaceId, agentId, taskId);
        Kept kept = tasks.get(key);
        Totals before = kept == null || kept.at().plus(TTL).isBefore(clock.instant()) ? Totals.NONE : kept.totals();
        Totals after = before.plus(part);
        tasks.put(key, new Kept(after, clock.instant()));
        return after;
    }

    synchronized int size() {
        return tasks.size();
    }

    private static String key(String workspaceId, String agentId, String taskId) {
        return workspaceId + '\u0000' + agentId + '\u0000' + taskId;
    }
}
