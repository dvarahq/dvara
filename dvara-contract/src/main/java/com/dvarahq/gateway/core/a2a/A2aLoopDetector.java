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
package com.dvarahq.gateway.core.a2a;

/**
 * Detects runaway delegation patterns in an A2A hop chain — cycling delegation
 * (A→B→A→B…) or excessive hop rate sharing one session. A2A-native from day one:
 * the unit is an agent hop, not an MCP tool call, and the cycle notion spans agents.
 *
 * <p>Default: no loop (no-op detector). Licensed override: full chain analysis.</p>
 */
public interface A2aLoopDetector {

    A2aLoopDetectionResult evaluate(A2aRequest request);

    /**
     * Forgets the hop history of one session in one workspace. The session id is the caller's choice, so it
     * is only unique within a workspace, as for {@link A2aSessionTracker#killSession(String, String)}.
     */
    default void reset(String workspaceId, String sessionId) {
    }

    /**
     * Whether this loop ends the session: a repetition or a cycle, with auto-kill on for the hop's key or
     * workspace. Never a rate verdict, which is load. On unless a detector knows the settings.
     */
    default boolean killsSession(A2aRequest request, A2aLoopDetectionResult result) {
        return result.loopDetected() && !"rate".equals(result.loopType());
    }
}