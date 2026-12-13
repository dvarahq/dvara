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
package com.dvarahq.gateway.core.session;

import java.io.Serializable;
import java.util.List;

/**
 * The three loop rules both planes' session loop detectors apply, as one pure function.
 *
 * <p>Pure so that the history can live in the embedded cluster and be judged on the member that owns it, and give
 * exactly the verdict the in-memory detector gives on the same hops: repetition (the same call N times running),
 * cycle (a pattern of length 2 to {@code cycleMaxLength} repeated {@code cycleRepetitions} times), and rate (more
 * than {@code maxCallsPerMinute} in the last 60 seconds).
 *
 * <p>Serializable, and holds JDK types only, because it travels to the member that owns the history.
 */
public record LoopRules(int repetitionThreshold, int cycleMaxLength, int cycleRepetitions, int maxCallsPerMinute,
                        int historySize) implements Serializable {

    /** A loop found, with what the plane needs to word its message. {@code length} and {@code repetitions} are the
     * cycle's; for repetition and rate they are the rule's threshold. */
    public record Verdict(String loopType, int length, int repetitions) implements Serializable {
        public static final Verdict NONE = new Verdict(null, 0, 0);

        public boolean loopDetected() {
            return loopType != null;
        }
    }

    /**
     * Judges a history whose last entry is the call being judged.
     *
     * @param calls the call keys, oldest first
     * @param times each call's time in epoch milliseconds, oldest first
     */
    public Verdict evaluate(List<String> calls, List<Long> times, long nowMillis) {
        if (calls.isEmpty()) {
            return Verdict.NONE;
        }
        if (consecutiveRepetitions(calls) >= repetitionThreshold) {
            return new Verdict("repetition", repetitionThreshold, repetitionThreshold);
        }
        Verdict cycle = cycle(calls);
        if (cycle.loopDetected()) {
            return cycle;
        }
        return rate(times, nowMillis);
    }

    /** Separates an entry's time from its call, in the encoded history {@link #appendAndEvaluate} keeps. */
    public static final char TIME_SEP = '\u0001';
    /** Separates a call from its parent chain's hash, in the encoded history. */
    public static final char PARENT_SEP = '\u0002';

    /**
     * Appends one call to an encoded history and judges it, the one way every store does it. The
     * history is changed in place: the call is kept unless it is refused.
     *
     * <p>The history is a list of strings, JDK types only, so members of different versions can hold each other's
     * entries: {@code "<millis>\u0001<call>"} for a call with no parent chain, {@code "<millis>\u0001<call>\u0002<parent>"}
     * for a call made from a known parent chain, and {@code "<millis>"} alone for a sibling (below).
     *
     * <p><b>Siblings count as one call.</b> A call with a {@code parent} (an A2A hop that arrived with a
     * verified delegation chain; {@code parent} is a hash of that chain) that repeats a call already in the history
     * with the same parent, with no parentless call after it, is a sibling: parallel work from one chain, not
     * recursion. It is kept as a time only. So it counts toward the rate rule and never toward the repetition or cycle
     * rule. Real recursion changes the parent chain each round, so it is kept as a call and judged as before. A call
     * with no parent between two such calls ends the run: an agent that dropped its chain may be looping, so the calls
     * are judged as calls. A {@code null} parent (the MCP plane, a hop with no chain) keeps every call, as before.
     *
     * @param parent a hash of the parent chain, or null when the call has none
     * @return the verdict. A call refused for the rate has been taken out of {@code history} again; one refused as a
     *         repetition or a cycle stays, with the time {@link #REFUSED}
     */
    public Verdict appendAndEvaluate(List<String> history, String call, String parent, long nowMillis) {
        boolean sibling = parent != null && isSibling(history, call, parent);
        history.add(sibling ? Long.toString(nowMillis)
                : nowMillis + String.valueOf(TIME_SEP) + call + (parent != null ? PARENT_SEP + parent : ""));
        while (history.size() > Math.max(1, historySize)) {
            history.remove(0);
        }
        List<String> calls = new java.util.ArrayList<>(history.size());
        List<Long> times = new java.util.ArrayList<>(history.size());
        for (String item : history) {
            int at = item.indexOf(TIME_SEP);
            times.add(Long.parseLong(at < 0 ? item : item.substring(0, at)));
            if (at >= 0) {
                calls.add(callOf(item, at));
            }
        }
        // A sibling adds no call, so only the rate rule can refuse it.
        Verdict verdict = sibling ? rate(times, nowMillis) : evaluate(calls, times, nowMillis);
        if (verdict.loopDetected()) {
            String last = history.remove(history.size() - 1);
            if (!sibling && !"rate".equals(verdict.loopType())) {
                // A call refused as a repetition or a cycle stays in the pattern, so the next call that goes on
                // with the loop is refused too. Taken out, it broke the pattern: a three-tool cycle had 60 of 100 calls
                // served. It is kept with no time, so it never counts toward the rate.
                history.add(REFUSED + last.substring(last.indexOf(TIME_SEP)));
            }
        }
        return verdict;
    }

    /**
     * The time a refused repetition or cycle call is kept with: older than any minute, so the rate rule never
     * counts it. A member of an older build reads it as an ordinary old call.
     */
    public static final String REFUSED = "0";

    private static String callOf(String item, int timeSep) {
        int parentSep = item.indexOf(PARENT_SEP, timeSep + 1);
        return parentSep < 0 ? item.substring(timeSep + 1) : item.substring(timeSep + 1, parentSep);
    }

    /** The same call from the same parent, after the last call that had no parent. */
    private static boolean isSibling(List<String> history, String call, String parent) {
        String wanted = call + PARENT_SEP + parent;
        for (int i = history.size() - 1; i >= 0; i--) {
            String item = history.get(i);
            int at = item.indexOf(TIME_SEP);
            if (at < 0) {
                continue;   // a sibling: a time only
            }
            if (item.indexOf(PARENT_SEP, at + 1) < 0) {
                return false;   // a call with no parent chain ends the run
            }
            if (item.regionMatches(at + 1, wanted, 0, wanted.length()) && item.length() == at + 1 + wanted.length()) {
                return true;
            }
        }
        return false;
    }

    private Verdict rate(List<Long> times, long nowMillis) {
        long cutoff = nowMillis - 60_000L;
        int recent = 0;
        // Every entry, not only the newest run: a refused call kept with no time sits among recent ones.
        for (long time : times) {
            if (time > cutoff) {
                recent++;
            }
        }
        return recent > maxCallsPerMinute ? new Verdict("rate", maxCallsPerMinute, maxCallsPerMinute) : Verdict.NONE;
    }

    private static int consecutiveRepetitions(List<String> calls) {
        String last = calls.get(calls.size() - 1);
        int count = 0;
        for (int i = calls.size() - 1; i >= 0 && calls.get(i).equals(last); i--) {
            count++;
        }
        return count;
    }

    private Verdict cycle(List<String> calls) {
        int size = calls.size();
        for (int len = 2; len <= cycleMaxLength && len * cycleRepetitions <= size; len++) {
            int reps = 1;
            // The newest `len` calls are the pattern; walk back one pattern at a time while it repeats.
            while (reps < cycleRepetitions) {
                int start = size - (reps + 1) * len;
                if (start < 0) {
                    break;
                }
                boolean match = true;
                for (int j = 0; j < len; j++) {
                    if (!calls.get(start + j).equals(calls.get(size - len + j))) {
                        match = false;
                        break;
                    }
                }
                if (!match) {
                    break;
                }
                reps++;
            }
            if (reps >= cycleRepetitions) {
                return new Verdict("cycle", len, reps);
            }
        }
        return Verdict.NONE;
    }
}
