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
 * The loop-guard settings for one call: the key's own, then the workspace's, then the gateway's.
 *
 * <p>The MCP plane's detector resolves them; the A2A hop detector asks it, so one set of settings governs MCP calls,
 * MCP tasks, A2A task creations and A2A hops. The cycle settings are the gateway's.
 */
public interface LoopSettings {

    /**
     * The rules a call made in {@code workspaceId} with {@code apiKeyId} is judged by, or null when loop detection is
     * off for the workspace (or for the whole gateway).
     */
    LoopRules rulesFor(String workspaceId, String apiKeyId);

    /** Whether a repetition or a cycle ends the session; never the rate rule. */
    boolean autoKill(String workspaceId, String apiKeyId);
}
