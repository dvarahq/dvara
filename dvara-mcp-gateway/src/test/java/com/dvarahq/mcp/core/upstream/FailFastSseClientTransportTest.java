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
package com.dvarahq.mcp.core.upstream;

import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** The wrapper around the SDK's legacy SSE transport, on its own. */
class FailFastSseClientTransportTest {

    /** A stand-in for the SDK's transport: sends at once, and hands back the handler for answers. */
    private static final class Delegate implements McpClientTransport {
        Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler;

        @Override
        public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
            this.handler = handler;
            return Mono.empty();
        }

        @Override
        public Mono<Void> closeGracefully() {
            return Mono.empty();
        }

        @Override
        public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
            return Mono.empty();
        }

        @Override
        public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
            return null;
        }

        void answer(String id) {
            handler.apply(Mono.just(new McpSchema.JSONRPCResponse("2.0", id, Map.of(), null))).block();
        }
    }

    private final Delegate delegate = new Delegate();
    private final AtomicReference<Consumer<Throwable>> streamFailed = new AtomicReference<>();
    private final FailFastSseClientTransport transport = new FailFastSseClientTransport(listener -> {
        streamFailed.set(listener);
        return delegate;
    }, Duration.ofSeconds(30));

    private static McpSchema.JSONRPCRequest request(String id) {
        return new McpSchema.JSONRPCRequest("tools/call", id, Map.of());
    }

    @Test
    void anAnsweredRequestLeavesNothingWaiting() {
        transport.connect(in -> in).block();
        Mono<Void> sent = transport.sendMessage(request("1")).cache();
        sent.subscribe();
        assertThat(transport.waitingCount()).isEqualTo(1);

        delegate.answer("1");

        sent.block(Duration.ofSeconds(1));
        assertThat(transport.waitingCount()).isZero();
    }

    @Test
    void aFailedStreamFailsTheWaitingRequestAndEveryLaterMessage_withItsCause() {
        transport.connect(in -> in).block();
        Mono<Void> sent = transport.sendMessage(request("1")).cache();
        sent.subscribe(v -> { }, e -> { });
        IOException cause = new IOException("stream lost");

        streamFailed.get().accept(cause);

        assertThat(catchThrowable(() -> sent.block(Duration.ofSeconds(1)))).hasCause(cause);
        assertThat(catchThrowable(() -> transport.sendMessage(request("2")).block(Duration.ofSeconds(1))))
                .hasCause(cause);
        assertThat(catchThrowable(() -> transport.sendMessage(
                new McpSchema.JSONRPCNotification("notifications/initialized", null)).block(Duration.ofSeconds(1))))
                .hasCause(cause);
        assertThat(transport.waitingCount()).isZero();
    }

    @Test
    void aNotificationIsNotHeldForAnAnswer() {
        transport.connect(in -> in).block();

        transport.sendMessage(new McpSchema.JSONRPCNotification("notifications/initialized", null))
                .block(Duration.ofSeconds(1));

        assertThat(transport.waitingCount()).isZero();
    }
}
