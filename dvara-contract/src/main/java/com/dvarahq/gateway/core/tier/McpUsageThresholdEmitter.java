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
package com.dvarahq.gateway.core.tier;

/**
 * Usage nudges for MCP calls: told the calling workspace after each recorded MCP call, an implementation may compare
 * the workspace's calls this month with a plan's band and note each threshold newly crossed (80, 100 and 110
 * percent).
 *
 * <p>A pure nudge: it never refuses a call. {@link #NOOP} is the default where no emitter is installed, and then no
 * threshold is noted. Implementations <b>must not throw</b> onto the MCP request path.
 */
public interface McpUsageThresholdEmitter {

    int WARN_PCT = 80;
    int SOFT_PCT = 100;
    int HARD_PCT = 110;

    /**
     * Evaluates the calling workspace's month-to-date MCP calls. Does nothing for a null or blank workspace id, or
     * for a workspace with no band.
     */
    void evaluate(String workspaceId);

    /** No-op implementation, for a context with no emitter bean. */
    McpUsageThresholdEmitter NOOP = workspaceId -> { /* nothing */ };
}