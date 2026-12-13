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

/**
 * Where a session's loop history is kept when it is shared by every gateway.
 *
 * <p>The session loop detectors kept their history per pod. With a session's calls spread over N pods, each pod saw
 * one call in N, so a loop was caught about N times later, or not at all. A store appends the call and judges
 * the whole history in one step, and does not keep a call it refuses.
 *
 * <p>It must not hold a call up for long. When it cannot answer in time it returns {@code null}, and the detector
 * judges the call on its own pod's history instead: a loop check never fails a call.
 */
public interface LoopHistoryStore {

    /**
     * Appends {@code call} to the history under {@code key} and judges it under {@code rules}, as
     * {@link LoopRules#appendAndEvaluate} does.
     *
     * @param key a plane and a {@link SessionKey}, so MCP tool calls and A2A hops are separate histories
     * @param parent a hash of the delegation chain the call was made from, or null: the same call from the same
     *               parent is a sibling and counts as one call
     * @return the verdict, or {@code null} when the store could not answer and the caller must use its own history
     */
    LoopRules.Verdict appendAndEvaluate(String key, String call, String parent, long nowMillis, LoopRules rules);

    /** A call with no parent chain: every call is kept, as on the MCP plane. */
    default LoopRules.Verdict appendAndEvaluate(String key, String call, long nowMillis, LoopRules rules) {
        return appendAndEvaluate(key, call, null, nowMillis, rules);
    }
}
