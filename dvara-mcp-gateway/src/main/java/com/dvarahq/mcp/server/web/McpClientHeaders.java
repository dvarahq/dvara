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
package com.dvarahq.mcp.server.web;

import com.dvarahq.gateway.core.mcp.McpUpstreamAuthRules;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The calling client's headers an MCP server could have forwarded to it. Captured on both surfaces, REST and
 * {@code /mcp}; a server forwards only the names on its own allow-list, which is empty by default.
 */
public final class McpClientHeaders {

    /** The most headers captured from one request. */
    static final int MAX = 64;

    private McpClientHeaders() {
    }

    /**
     * Every header {@link McpUpstreamAuthRules#isForwardable} allows, by lower-case name with the first value. Never
     * {@code Authorization}, a cookie, a hop-by-hop header or one the gateway sets itself.
     */
    public static Map<String, String> capture(HttpServletRequest request) {
        Map<String, String> out = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements() && out.size() < MAX) {
            String name = names.nextElement();
            if (name == null || "dpop".equalsIgnoreCase(name) || !McpUpstreamAuthRules.isForwardable(name)) {
                continue;
            }
            String value = request.getHeader(name);
            if (value != null && value.length() <= McpUpstreamAuthRules.MAX_VALUE_LENGTH) {
                out.putIfAbsent(name.toLowerCase(Locale.ROOT), value);
            }
        }
        return out;
    }
}
