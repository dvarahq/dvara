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
 * Result of A2A loop detection on a hop. Unlike MCP loop detection (repeated
 * tool calls), the A2A detector is delegation-chain-aware — it looks for cycles
 * in the agent-to-agent call chain (A→B→A→B…) sharing one session.
 */
public record A2aLoopDetectionResult(boolean loopDetected, String loopType, String message, String sessionId) {

    public static final A2aLoopDetectionResult NO_LOOP = new A2aLoopDetectionResult(false, null, null, null);

    public static A2aLoopDetectionResult detected(String loopType, String message, String sessionId) {
        return new A2aLoopDetectionResult(true, loopType, message, sessionId);
    }
}