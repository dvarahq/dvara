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

import java.time.Instant;

public record McpServerHealthResult(
        boolean reachable,
        int httpStatus,
        long latencyMs,
        String errorMessage,
        Instant checkedAt
) {

    public static McpServerHealthResult healthy(int httpStatus, long latencyMs) {
        return new McpServerHealthResult(true, httpStatus, latencyMs, null, Instant.now());
    }

    public static McpServerHealthResult unhealthy(String error) {
        return new McpServerHealthResult(false, 0, 0, error, Instant.now());
    }
}