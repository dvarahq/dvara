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

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * What a caller of {@code /mcp} gets of the progress an upstream server sends for its call: its own token,
 * values that increase, at most one notification an interval with the latest kept, the message cut and screened, the
 * server's {@code _meta} left out, and nothing once the call is answered.
 */
class McpProgressRelayTest {

    private final List<McpSchema.ProgressNotification> sent = new CopyOnWriteArrayList<>();
    private final Consumer<McpSchema.JSONRPCNotification> notify = n -> {
        assertThat(n.method()).isEqualTo(McpSchema.METHOD_NOTIFICATION_PROGRESS);
        sent.add((McpSchema.ProgressNotification) n.params());
    };
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private McpProgressRelay relay(Duration interval) {
        return new McpProgressRelay("caller-token", notify, meters, interval);
    }

    @Test
    void eachValueGoesOutUnderTheCallersToken() {
        McpProgressRelay relay = relay(Duration.ZERO);

        relay.onProgress(1, 4.0, "one");
        await().until(() -> sent.size() == 1);
        relay.onProgress(2, 4.0, "two");
        await().until(() -> sent.size() == 2);

        assertThat(sent).extracting(McpSchema.ProgressNotification::progressToken).containsOnly("caller-token");
        assertThat(sent).extracting(McpSchema.ProgressNotification::progress).containsExactly(1.0, 2.0);
        assertThat(sent).extracting(McpSchema.ProgressNotification::total).containsExactly(4.0, 4.0);
        assertThat(sent).extracting(McpSchema.ProgressNotification::message).containsExactly("one", "two");
        assertThat(sent).extracting(McpSchema.ProgressNotification::meta).containsOnlyNulls();
        assertThat(meters.counter(McpProgressRelay.METRIC, "outcome", "relayed").count()).isEqualTo(2);
    }

    /** "The progress value MUST increase with each notification": a server value that does not is dropped. */
    @Test
    void aValueThatDoesNotIncreaseIsDropped() {
        McpProgressRelay relay = relay(Duration.ZERO);

        relay.onProgress(5, null, "five");
        await().until(() -> sent.size() == 1);
        relay.onProgress(5, null, "five again");
        await().until(() -> meters.counter(McpProgressRelay.METRIC, "outcome", "dropped").count() == 1);
        relay.onProgress(3, null, "back");
        await().until(() -> meters.counter(McpProgressRelay.METRIC, "outcome", "dropped").count() == 2);
        relay.onProgress(6, null, "six");
        await().until(() -> sent.size() == 2);

        assertThat(sent).extracting(McpSchema.ProgressNotification::message).containsExactly("five", "six");
    }

    /**
     * A flood: 10,000 values as fast as the server can send them reach the caller as a handful, the last one among
     * them. MCP: "Both parties SHOULD implement rate limiting to prevent flooding".
     */
    @Test
    void aFloodIsCoalescedAndTheLatestValueStillArrives() {
        McpProgressRelay relay = relay(Duration.ofMillis(100));
        long started = System.nanoTime();

        for (int i = 1; i <= 10_000; i++) {
            relay.onProgress(i, 10_000.0, "step " + i);
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> !sent.isEmpty() && sent.getLast().progress() == 10_000);

        long elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertThat(sent.size()).as("at most one each 100 ms, and the first at once")
                .isLessThanOrEqualTo((int) (elapsedMs / 100) + 2);
        assertThat(meters.counter(McpProgressRelay.METRIC, "outcome", "coalesced").count())
                .isEqualTo(10_000 - sent.size());
    }

    /** "Progress notifications MUST stop after completion": a value waiting for its interval is dropped at close. */
    @Test
    void nothingIsSentOnceTheCallIsAnswered() throws Exception {
        McpProgressRelay relay = relay(Duration.ofMillis(300));
        relay.onProgress(1, null, "first");
        await().until(() -> sent.size() == 1);
        relay.onProgress(2, null, "waiting");

        relay.close();
        relay.onProgress(3, null, "after");
        Thread.sleep(500);

        assertThat(sent).extracting(McpSchema.ProgressNotification::message).containsExactly("first");
    }

    @Test
    void aLongMessageIsCutAndTheScreenDecides() {
        McpProgressRelay relay = relay(Duration.ZERO);
        relay.screen(message -> message.startsWith("bad") ? null : message);

        relay.onProgress(1, null, "x".repeat(5_000));
        await().until(() -> sent.size() == 1);
        relay.onProgress(2, null, "bad text");
        await().until(() -> sent.size() == 2);

        assertThat(sent.get(0).message()).hasSize(McpProgressRelay.MAX_MESSAGE_CHARS);
        assertThat(sent.get(1).message()).as("removed; the values still go").isNull();
        assertThat(sent.get(1).progress()).isEqualTo(2.0);
    }

    /** A screen that fails passes no message on. */
    @Test
    void aScreenThatFailsRemovesTheMessage() {
        McpProgressRelay relay = relay(Duration.ZERO);
        relay.screen(message -> {
            throw new IllegalStateException("scanner down");
        });

        relay.onProgress(1, null, "anything");
        await().until(() -> sent.size() == 1);

        assertThat(sent.getFirst().message()).isNull();
    }

    /**
     * After an approval hold the server's values count on from the hold's last one, so the caller's still
     * increase; without that the server's first value, 1, would follow the hold's 7 and be dropped.
     */
    @Test
    void afterAHoldTheServersValuesCountOnFromIt() {
        McpProgressRelay relay = relay(Duration.ZERO);
        relay.held("appr-1", Instant.now().plusSeconds(60), Duration.ofSeconds(7));

        relay.onProgress(1, 3.0, "server one");
        await().until(() -> sent.size() == 2);

        assertThat(sent.get(0).progress()).isEqualTo(7.0);
        assertThat(sent.get(0).meta()).containsEntry("dvara/approval_id", "appr-1");
        assertThat(sent.get(1).progress()).isEqualTo(9.0);
        assertThat(sent.get(1).total()).isEqualTo(11.0);
        assertThat(sent.get(1).message()).isEqualTo("server one");
    }

    /** No progressToken, or an answer that cannot carry a notification, means no relay at all. */
    @Test
    void thereIsNoRelayWithoutATokenOrAStream() {
        McpSchema.CallToolRequest withToken = McpSchema.CallToolRequest.builder().name("s__t")
                .arguments(Map.of()).progressToken("t").build();
        McpSchema.CallToolRequest without = McpSchema.CallToolRequest.builder().name("s__t")
                .arguments(Map.of()).build();
        McpTransportContext stream = McpTransportContext.create(Map.of(DvaraNativeMcpHandler.NOTIFY_KEY, notify));
        McpTransportContext json = McpTransportContext.create(Map.of());

        assertThat(McpProgressRelay.forCall(stream, withToken, meters)).isNotNull();
        assertThat(McpProgressRelay.forCall(stream, without, meters)).isNull();
        assertThat(McpProgressRelay.forCall(json, withToken, meters)).isNull();
    }
}
