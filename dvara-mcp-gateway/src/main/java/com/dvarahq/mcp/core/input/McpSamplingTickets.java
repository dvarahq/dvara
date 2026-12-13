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
package com.dvarahq.mcp.core.input;

import com.dvarahq.gateway.core.mcp.McpSamplingOrigin;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One-call tickets that tie a sampling model call on {@code /v1} to the MCP server that asked for it.
 *
 * <p>{@link LoopbackSamplingExecutor} issues a ticket for each model call, sends it as {@value #HEADER} on its own
 * {@code POST /v1/chat/completions}, and closes it when the call returns. {@code McpSamplingOriginFilter} looks the
 * ticket up and holds the origin on the request's thread, where the audit enricher adds it to the
 * {@code GATEWAY_RESPONSE} record. A ticket is 256 random bits, lives only in this process and only for its call, so a
 * caller cannot mark its own {@code /v1} call as server-originated: an unknown ticket is ignored. A model call the
 * gateway sends to another process ({@code llm-base-url} pointing at a load balancer) is not marked; it is still joined
 * to the MCP events by its trace id.</p>
 */
public class McpSamplingTickets {

    /** The header the loopback call carries its ticket in. */
    public static final String HEADER = "X-Dvara-Sampling-Ticket";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, McpSamplingOrigin> open = new ConcurrentHashMap<>();

    /** A new ticket for one model call. Close it when the call returns. */
    public String issue(McpSamplingOrigin origin) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        open.put(ticket, origin);
        return ticket;
    }

    /** The origin a ticket was issued for, or null when it is unknown or closed. */
    public McpSamplingOrigin find(String ticket) {
        return ticket == null || ticket.isBlank() ? null : open.get(ticket);
    }

    public void close(String ticket) {
        if (ticket != null) {
            open.remove(ticket);
        }
    }

    /** Tickets open now; for tests. */
    int openCount() {
        return open.size();
    }
}
