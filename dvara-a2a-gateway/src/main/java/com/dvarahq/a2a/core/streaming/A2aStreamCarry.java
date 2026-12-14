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

import com.dvarahq.core.enforcement.ContinuationGroupId;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The end of the text each A2A task has streamed, kept so that a resumed stream is scanned as a continuation of it
 *.
 *
 * <p>A caller whose stream drops resumes the task with {@code tasks/resubscribe}, and the peer carries on where it
 * stopped. Each connection has its own guard, so a value split at the break was seen as two halves and matched by
 * neither: {@code alexander.hamilton@treasury} before the drop and {@code .example.com} after it. The guard now
 * records, per continuation group, the last characters each stream read from the peer; the guard of a resumed
 * stream puts them in front of the same group and scans the two together. Only what the new stream delivers can be
 * changed or refused: the carried text is context, and a finding wholly inside it is not reported again.
 *
 * <p><b>Keyed by workspace, agent and task</b>, so one tenant's text never joins another's and two tasks never join
 * each other. <b>Held in this pod's memory</b>, as the task lifecycle is: a resume that lands on another pod is
 * scanned without the carry, as before. Bounded to {@link #MAX_TASKS} tasks, least recently used first out, and an
 * entry older than {@link #TTL} is not used.
 */
public final class A2aStreamCarry {

    /** Characters kept per continuation group. Long enough for any structured value a detector matches. */
    public static final int DEFAULT_CHARACTERS = 256;

    /** Tasks kept at once; the least recently used is dropped first. */
    static final int MAX_TASKS = 10_000;

    /** Continuation groups kept per task; the oldest is dropped first. */
    static final int MAX_GROUPS = 32;

    /** How long a task's carry is used after its stream ended. */
    static final Duration TTL = Duration.ofHours(1);

    private record Kept(Map<ContinuationGroupId, String> tails, Instant at) {
    }

    private final int characters;
    private final Clock clock;
    private final Map<String, Kept> tasks = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Kept> eldest) {
            return size() > MAX_TASKS;
        }
    };

    public A2aStreamCarry() {
        this(DEFAULT_CHARACTERS);
    }

    /** @param characters how much of each group's end to keep; 0 or less turns the carry off */
    public A2aStreamCarry(int characters) {
        this(characters, Clock.systemUTC());
    }

    A2aStreamCarry(int characters, Clock clock) {
        this.characters = Math.max(characters, 0);
        this.clock = clock;
    }

    /** Characters kept per group; 0 when the carry is off. */
    public int characters() {
        return characters;
    }

    /** The tails a task's earlier stream left, by group; empty when there are none or they have expired. */
    public synchronized Map<ContinuationGroupId, String> get(String workspaceId, String agentId, String taskId) {
        if (characters == 0 || taskId == null) {
            return Map.of();
        }
        String key = key(workspaceId, agentId, taskId);
        Kept entry = tasks.get(key);
        if (entry == null) {
            return Map.of();
        }
        if (entry.at().plus(TTL).isBefore(clock.instant())) {
            tasks.remove(key);
            return Map.of();
        }
        return entry.tails();
    }

    /** Records the tails a task's stream ended with, replacing any earlier ones. */
    public synchronized void put(String workspaceId, String agentId, String taskId,
                                 Map<ContinuationGroupId, String> tails) {
        if (characters == 0 || taskId == null || tails.isEmpty()) {
            return;
        }
        Map<ContinuationGroupId, String> kept = new LinkedHashMap<>();
        int skip = Math.max(tails.size() - MAX_GROUPS, 0);
        for (Map.Entry<ContinuationGroupId, String> e : tails.entrySet()) {
            if (skip > 0) {
                skip--;
                continue;
            }
            kept.put(e.getKey(), tail(e.getValue()));
        }
        tasks.put(key(workspaceId, agentId, taskId), new Kept(Map.copyOf(kept), clock.instant()));
    }

    /** The last {@link #characters()} of {@code text}. */
    String tail(String text) {
        return text.length() <= characters ? text : text.substring(text.length() - characters);
    }

    synchronized int size() {
        return tasks.size();
    }

    private static String key(String workspaceId, String agentId, String taskId) {
        return workspaceId + '\u0000' + agentId + '\u0000' + taskId;
    }
}
