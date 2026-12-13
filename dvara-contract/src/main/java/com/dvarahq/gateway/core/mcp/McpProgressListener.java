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
 * Told of each progress notification an upstream MCP server sends for a call, so the gateway can pass it on
 * to a caller that asked for progress. The connector calls it with the server's values as sent; the token is the
 * gateway's own, already matched to this call, so it is not passed on.
 *
 * <p>An implementation must not block and must not throw; the connector ignores what it throws.
 */
@FunctionalInterface
public interface McpProgressListener {

    /**
     * @param progress the server's progress value
     * @param total    the server's total, or {@code null} when it sent none
     * @param message  the server's message, or {@code null} when it sent none
     */
    void onProgress(double progress, Double total, String message);
}
