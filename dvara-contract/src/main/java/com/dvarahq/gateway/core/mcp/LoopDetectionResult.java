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
package com.dvarahq.gateway.core.mcp;

/**
 * Result of loop detection evaluation on an MCP request.
 */
public record LoopDetectionResult(
        boolean loopDetected,
        String loopType,
        String message,
        String sessionId) {

    public static final LoopDetectionResult NO_LOOP = new LoopDetectionResult(false, null, null, null);

    public static LoopDetectionResult detected(String loopType, String message, String sessionId) {
        return new LoopDetectionResult(true, loopType, message, sessionId);
    }
}