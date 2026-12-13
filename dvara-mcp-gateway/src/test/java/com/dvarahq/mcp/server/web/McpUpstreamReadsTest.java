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

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** The upstream reads of one pod's {@code subscriptions/listen} streams, shared per caller and interval. */
class McpUpstreamReadsTest {

    private final AtomicLong now = new AtomicLong();
    private final McpUpstreamReads reads = new McpUpstreamReads(now::get);
    private final AtomicInteger made = new AtomicInteger();
    private static final Duration MINUTE = Duration.ofMinutes(1);

    private McpUpstreamReads.Result read(String caller, String item) {
        return reads.read(caller, item, MINUTE, () -> new McpUpstreamReads.Result("d" + made.incrementAndGet(), true));
    }

    @Test
    void oneCallerReadsAnItemOncePerInterval() {
        String caller = McpUpstreamReads.caller("ws-1", "dvara_key", null);

        assertThat(read(caller, "prompts/list").digest()).isEqualTo("d1");
        now.addAndGet(MINUTE.toNanos() - 1);
        assertThat(read(caller, "prompts/list").digest()).isEqualTo("d1");
        now.addAndGet(1);
        assertThat(read(caller, "prompts/list").digest()).isEqualTo("d2");
        assertThat(reads.reads()).isEqualTo(2);
    }

    @Test
    void callersAndItemsAreNeverShared() {
        String one = McpUpstreamReads.caller("ws-1", "key_1", null);

        read(one, "prompts/list");
        read(one, "resources/list");
        read(McpUpstreamReads.caller("ws-1", "key_2", null), "prompts/list");
        read(McpUpstreamReads.caller("ws-2", "key_1", null), "prompts/list");
        read(McpUpstreamReads.caller("ws-1", "key_1", "curated"), "prompts/list");

        assertThat(made).hasValue(5);
    }

    @Test
    void theCredentialIsKeptOnlyAsADigest() {
        assertThat(McpUpstreamReads.caller("ws-1", "dvara_secret_key", null)).startsWith("ws-1\n")
                .doesNotContain("dvara_secret_key");
    }

    @Test
    void aReadThatThrowsIsUnknown() {
        McpUpstreamReads.Result result = reads.read("c", "prompts/list", MINUTE, () -> {
            throw new IllegalStateException("down");
        });

        assertThat(result.digest()).isNull();
        assertThat(result.offered()).isFalse();
    }

    @Test
    void slotsNobodyReadsAreDroppedWhenANewOneIsAdded() {
        read("a", "prompts/list");
        read("b", "prompts/list");
        now.addAndGet(4 * MINUTE.toNanos());

        read("c", "prompts/list");

        assertThat(reads.size()).isEqualTo(1);
    }
}
