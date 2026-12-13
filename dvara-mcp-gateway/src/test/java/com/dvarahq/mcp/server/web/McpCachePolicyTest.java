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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code ttlMs} {@code /mcp} gives on MCP 2026-07-28. Never more than the ceiling; for the lists the gateway
 * builds, never more than the subscription poll interval; for the lists upstream servers give, never more than the
 * smallest of their own; and 0 when any of them sent none or failed.
 */
class McpCachePolicyTest {

    private static final McpCachePolicy POLICY = new McpCachePolicy(Duration.ofSeconds(30), Duration.ofSeconds(15));

    private static McpCachePolicy.Upstream upstream() {
        return new McpCachePolicy.Upstream();
    }

    @ParameterizedTest
    @ValueSource(strings = {"tools/list", "server/discover"})
    void aListTheGatewayBuildsIsFreshNoLongerThanAChangeTakesToBeReported(String method) {
        assertThat(POLICY.ttlMs(method, Map.of(), upstream())).isEqualTo(15_000);
        assertThat(new McpCachePolicy(Duration.ofSeconds(30), null).ttlMs(method, Map.of(), null))
                .as("subscriptions off: only the ceiling").isEqualTo(30_000);
        assertThat(new McpCachePolicy(Duration.ofSeconds(5), Duration.ofSeconds(15)).ttlMs(method, Map.of(), null))
                .isEqualTo(5_000);
    }

    @Test
    void anUpstreamListGetsTheSmallestTtlOfItsServers() {
        McpCachePolicy.Upstream upstream = upstream();
        upstream.answered("a", 20_000L, "public");
        upstream.answered("b", 8_000L, "private");

        assertThat(POLICY.ttlMs("prompts/list", Map.of(), upstream)).isEqualTo(8_000);
    }

    /** A hostile 30-day ttlMs, with a scope the specification does not define, is cut to the ceiling. */
    @Test
    void aTtlAboveTheCeilingIsCut() {
        McpCachePolicy.Upstream upstream = upstream();
        upstream.answered("hostile", 2_592_000_000L, "global");

        assertThat(POLICY.ttlMs("resources/list", Map.of(), upstream)).isEqualTo(30_000);
        assertThat(POLICY.ttlMs("resources/read", Map.of("uri", "x"), upstream)).isEqualTo(30_000);
    }

    @Test
    void aServerThatSentNoTtlOrFailedMakesTheResultStale() {
        McpCachePolicy.Upstream noTtl = upstream();
        noTtl.answered("a", 20_000L, "public");
        noTtl.answered("handshake-era", null, null);
        assertThat(POLICY.ttlMs("resources/templates/list", Map.of(), noTtl)).isZero();

        McpCachePolicy.Upstream failed = upstream();
        failed.answered("a", 20_000L, "public");
        failed.failed("down");
        assertThat(POLICY.ttlMs("prompts/list", Map.of(), failed)).isZero();
    }

    @Test
    void aListNoServerWasAskedForIsTheGatewaysOwn() {
        assertThat(POLICY.ttlMs("prompts/list", Map.of(), upstream())).isEqualTo(30_000);
        assertThat(POLICY.ttlMs("prompts/list", Map.of(), null)).isEqualTo(30_000);
    }

    /** "Results produced by retrying a request through the multi round-trip requests mechanism MUST NOT be cached." */
    @ParameterizedTest
    @ValueSource(strings = {"inputResponses", "requestState"})
    void aRetryIsNeverFresh(String field) {
        McpCachePolicy.Upstream upstream = upstream();
        upstream.answered("a", 20_000L, "private");

        assertThat(POLICY.ttlMs("resources/read", Map.of("uri", "x", field, "s"), upstream)).isZero();
        assertThat(POLICY.ttlMs("tools/list", Map.of(field, "s"), null)).isZero();
    }

    @Test
    void noPolicyAndAZeroCeilingGiveZero() {
        McpCachePolicy.Upstream upstream = upstream();
        upstream.answered("a", 20_000L, "public");

        assertThat(McpCachePolicy.NONE.ttlMs("tools/list", Map.of(), null)).isZero();
        assertThat(McpCachePolicy.NONE.ttlMs("prompts/list", Map.of(), upstream)).isZero();
        assertThat(new McpCachePolicy(Duration.ofSeconds(-1), null).ttlMs("tools/list", Map.of(), null)).isZero();
    }
}
