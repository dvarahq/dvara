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
package com.dvarahq.gateway.core.net;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * How many bytes of an upstream's answer the gateway reads before refusing it, on the MCP and A2A planes.
 *
 * <p>An MCP tool result and an A2A peer's reply come from servers the gateway does not control, and the model then
 * reads them. Before, a reply of any size was read whole and parsed. Two limits, because the two kinds of answer
 * differ by an order of magnitude in normal use:</p>
 * <ul>
 *   <li>{@code max-body-bytes}: one whole answer (a JSON body), and one event of a stream. It is read up to the
 *       limit before anything parses it; a stated {@code Content-Length} over it is refused unread.</li>
 *   <li>{@code max-stream-bytes}: all the events of one streamed answer, counted as they are read.</li>
 * </ul>
 * <p>Zero or less turns a limit off. The fleet values are {@code dvara.mcp-gateway.response-limits.*} and
 * {@code a2a.response-limits.*}. A workspace's metadata can replace them with {@value #MCP_KEY_PREFIX}* and
 * {@value #A2A_KEY_PREFIX}*: a positive whole number replaces the fleet value; any other value is ignored, so a typo
 * never turns a limit off.</p>
 */
public record ResponseLimits(long maxBodyBytes, long maxStreamBytes) {

    public static final long DEFAULT_MAX_BODY_BYTES = 16L * 1024 * 1024;
    public static final long DEFAULT_MAX_STREAM_BYTES = 64L * 1024 * 1024;

    /** The fleet default when nothing is configured: the A2A plane's. */
    public static final ResponseLimits DEFAULTS = new ResponseLimits(DEFAULT_MAX_BODY_BYTES, DEFAULT_MAX_STREAM_BYTES);

    public static final long MCP_DEFAULT_MAX_BODY_BYTES = 4L * 1024 * 1024;
    public static final long MCP_DEFAULT_MAX_STREAM_BYTES = 16L * 1024 * 1024;

    /**
     * The MCP plane's default. Lower than the A2A plane's because of how the MCP SDK reads an answer: line by line,
     * with a read time that grows with the square of the line, and a JSON answer is one line. Measured on 1.8.5, a
     * 4 MB result took 3.6 seconds to read, so a 16 MiB one would not finish inside the SDK's 30-second request
     * timeout, and the call would fail as a server that did not answer. 4 MiB is still about a million tokens.
     */
    public static final ResponseLimits MCP_DEFAULTS = new ResponseLimits(MCP_DEFAULT_MAX_BODY_BYTES,
            MCP_DEFAULT_MAX_STREAM_BYTES);

    public static final String MCP_KEY_PREFIX = "mcp.response-limits.";
    public static final String A2A_KEY_PREFIX = "a2a.response-limits.";
    public static final String MAX_BODY_KEY = "max-body-bytes";
    public static final String MAX_STREAM_KEY = "max-stream-bytes";

    /** The request attribute that carries one call's limits to {@link ResponseLimitInterceptor}. */
    public static final String ATTRIBUTE = ResponseLimits.class.getName();

    /**
     * These limits with a workspace's own values laid over them.
     *
     * @param settings  the workspace's {@code governanceSettings()}; null keeps these limits
     * @param keyPrefix {@link #MCP_KEY_PREFIX} or {@link #A2A_KEY_PREFIX}
     */
    public ResponseLimits overriddenBy(Map<String, Object> settings, String keyPrefix) {
        if (settings == null || settings.isEmpty()) {
            return this;
        }
        Long body = positive(settings.get(keyPrefix + MAX_BODY_KEY));
        Long stream = positive(settings.get(keyPrefix + MAX_STREAM_KEY));
        if (body == null && stream == null) {
            return this;
        }
        return new ResponseLimits(body != null ? body : maxBodyBytes, stream != null ? stream : maxStreamBytes);
    }

    /**
     * What is wrong with a workspace's response-limit keys, for a save or an import that should refuse it. Each
     * present key must be a positive whole number of bytes. Empty when there is nothing wrong.
     */
    public static List<String> problems(Map<String, Object> settings) {
        List<String> problems = new ArrayList<>();
        if (settings == null) {
            return problems;
        }
        for (String prefix : List.of(MCP_KEY_PREFIX, A2A_KEY_PREFIX)) {
            for (String key : List.of(MAX_BODY_KEY, MAX_STREAM_KEY)) {
                Object value = settings.get(prefix + key);
                if (value != null && !(value instanceof String s && s.isBlank()) && positive(value) == null) {
                    problems.add(prefix + key + " must be a positive whole number of bytes, not '" + value + "'");
                }
            }
        }
        return problems;
    }

    /** A positive whole number, from a number or its text; null for anything else. */
    public static Long positive(Object value) {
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
