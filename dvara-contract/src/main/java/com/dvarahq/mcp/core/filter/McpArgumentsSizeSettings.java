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
package com.dvarahq.mcp.core.filter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The workspace setting that replaces the MCP plane's arguments limit, and the rule every writer applies (1.5).
 *
 * <p>the control plane writes {@value #WORKSPACE_KEY} (the workspace form, the size-limits page, the GitOps import) and the
 * gateway's {@code McpArgumentsSizeFilter} reads it, so the key, the default and the check live here, apart from the
 * filter. The filter's constants point at these.
 */
public final class McpArgumentsSizeSettings {

    /** The workspace metadata key that replaces the fleet limit. */
    public static final String WORKSPACE_KEY = "mcp.limits.max-arguments-bytes";
    /** 1 MiB: far more than a tool call needs to name what it acts on, small enough to scan and forward quickly. */
    public static final long DEFAULT_MAX_ARGUMENTS_BYTES = 1024L * 1024;

    private McpArgumentsSizeSettings() {
    }

    /**
     * What is wrong with a workspace's arguments limit, for a save or an import that should refuse it: a present value
     * must be a positive whole number of bytes. Empty when there is nothing wrong.
     */
    public static List<String> problems(Map<String, Object> settings) {
        List<String> problems = new ArrayList<>();
        Object value = settings == null ? null : settings.get(WORKSPACE_KEY);
        if (value != null && !(value instanceof String s && s.isBlank()) && positive(value) == null) {
            problems.add(WORKSPACE_KEY + " must be a positive whole number of bytes, not '" + value + "'");
        }
        return problems;
    }

    /**
     * A positive whole number, from a number or its text; null for anything else. The same rule as
     * {@code ResponseLimits.positive}, which the gateway reads the value with; a test keeps the two equal.
     */
    static Long positive(Object value) {
        long parsed;
        if (value instanceof Number n) {
            if (n.doubleValue() != Math.rint(n.doubleValue())) {
                return null;
            }
            parsed = n.longValue();
        } else if (value instanceof String s) {
            try {
                parsed = Long.parseLong(s.trim().replace("_", ""));
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            return null;
        }
        return parsed > 0 ? parsed : null;
    }
}
