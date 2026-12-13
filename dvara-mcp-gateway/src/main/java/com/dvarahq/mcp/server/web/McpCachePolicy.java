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

import com.dvarahq.mcp.core.McpDiscovery;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The caching hints {@code /mcp} gives on MCP {@code 2026-07-28}: how long a client may treat a result as
 * fresh ({@code ttlMs}), and who may keep it ({@code cacheScope}).
 *
 * <p><b>Scope.</b> Always {@code "private"}. Every list the gateway gives is built for one workspace, one key and an
 * optional virtual server, and the specification says {@code "private"} is for "filtered list results that vary per
 * user": such a result "MUST NOT be shared across authorization contexts". An upstream's {@code "public"} never widens
 * it, because the gateway filters what the upstream sent.
 *
 * <p><b>TTL.</b> Never more than {@code dvara.mcp-gateway.caching.max-ttl}.
 * <ul>
 *   <li>{@code tools/list} and {@code server/discover} are built by the gateway from its own catalog. While
 *       subscriptions are on, they get no more than the poll interval, so a client that caches is never staler than
 *       one that listens for {@code notifications/tools/list_changed}.</li>
 *   <li>{@code prompts/list}, {@code resources/list}, {@code resources/templates/list} and {@code resources/read} come
 *       from upstream servers. They get the smallest {@code ttlMs} of the servers that answered. A server that sent
 *       none (a handshake-era or REST server), or failed or was refused this time, counts as {@code 0}: the list is
 *       missing what it would have added.</li>
 *   <li>A request that carries {@code inputResponses} or {@code requestState} gets {@code 0}: the specification says
 *       its result "MUST NOT be cached".</li>
 * </ul>
 * The hints are advice to the caller. Every call is still governed when it is made, so a stale list never lets a
 * client call what it may no longer call.
 */
public final class McpCachePolicy {

    private static final Logger log = LoggerFactory.getLogger(McpCachePolicy.class);

    /** The transport-context key of the request's {@link Upstream} record. */
    public static final String CONTEXT_KEY = "dvara.mcp.cacheHints";
    /** The only scope the gateway gives. */
    public static final String PRIVATE = "private";

    /** The methods whose result the gateway builds from its own catalog. */
    static final Set<String> GATEWAY_BUILT = Set.of(McpSchema.METHOD_TOOLS_LIST, McpDiscovery.METHOD);

    /** {@code ttlMs: 0} everywhere: the behaviour and what a servlet with no policy gives. */
    public static final McpCachePolicy NONE = new McpCachePolicy(Duration.ZERO, null);

    /** Servers whose hint was cut or read differently, logged once each; bounded so it cannot grow without end. */
    private static final int MAX_LOGGED = 10_000;
    private final Set<String> logged = ConcurrentHashMap.newKeySet();

    private final long maxTtlMs;
    private final long gatewayBuiltTtlMs;

    /**
     * @param maxTtl       the longest {@code ttlMs} given; {@code null} or negative is {@code 0}
     * @param pollInterval the subscription poll interval while subscriptions are on, else {@code null}
     */
    public McpCachePolicy(Duration maxTtl, Duration pollInterval) {
        this.maxTtlMs = maxTtl == null || maxTtl.isNegative() ? 0 : maxTtl.toMillis();
        this.gatewayBuiltTtlMs = pollInterval == null || pollInterval.isNegative()
                ? maxTtlMs : Math.min(maxTtlMs, pollInterval.toMillis());
    }

    public long maxTtlMs() {
        return maxTtlMs;
    }

    /**
     * The {@code ttlMs} for a complete result of a cacheable method.
     *
     * @param method   the request's method
     * @param params   the request's params
     * @param upstream what the upstream servers asked for this request said, or {@code null}
     */
    public long ttlMs(String method, Object params, Upstream upstream) {
        if (isRetry(params)) {
            return 0;
        }
        if (GATEWAY_BUILT.contains(method)) {
            return gatewayBuiltTtlMs;
        }
        if (upstream == null || upstream.answers.isEmpty()) {
            // Nothing was asked (no active server, or a virtual server, which lists none): the list is the gateway's.
            return maxTtlMs;
        }
        long ttl = maxTtlMs;
        for (Answer answer : upstream.answers) {
            if (answer.ttlMs() == null) {
                return 0;
            }
            if (answer.ttlMs() > maxTtlMs) {
                once(answer.serverId() + "|clamp", () -> log.info("MCP server asked for a cache lifetime longer than "
                        + "the gateway gives; cut to the ceiling: server={} ttlMs={} max-ttl={}ms",
                        answer.serverId(), answer.ttlMs(), maxTtlMs));
            }
            ttl = Math.min(ttl, answer.ttlMs());
            String scope = answer.cacheScope();
            if (scope != null && !PRIVATE.equals(scope) && !"public".equals(scope)) {
                once(answer.serverId() + "|scope", () -> log.info("MCP server sent a cacheScope the specification "
                        + "does not define; the gateway gives \"private\": server={} cacheScope={}",
                        answer.serverId(), scope));
            }
        }
        return ttl;
    }

    private void once(String key, Runnable logIt) {
        if (logged.size() < MAX_LOGGED && logged.add(key)) {
            logIt.run();
        }
    }

    /** Whether the request is the retry of a multi round-trip request, whose result is not to be cached. */
    static boolean isRetry(Object params) {
        return params instanceof Map<?, ?> p && (p.containsKey("inputResponses") || p.containsKey("requestState"));
    }

    /** What one server said about caching the part of a result it gave, or {@code ttlMs == null} for "0". */
    record Answer(String serverId, Long ttlMs, String cacheScope) {
    }

    /**
     * What the upstream servers asked for one request said about caching. The handler fills it as it asks them, and
     * the servlet reads it when it shapes the answer. One request, one thread.
     */
    public static final class Upstream {

        private final List<Answer> answers = new ArrayList<>();

        /** A server answered; {@code ttlMs} is {@code null} when it sent none. */
        public void answered(String serverId, Long ttlMs, String cacheScope) {
            answers.add(new Answer(serverId, ttlMs, cacheScope));
        }

        /** A server failed or was refused: what it would have added is missing, so the result is not cached. */
        public void failed(String serverId) {
            answers.add(new Answer(serverId, null, null));
        }
    }
}
