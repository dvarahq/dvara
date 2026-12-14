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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A peer agent's answer is bounded before it is parsed. Each test runs against a real HTTP server that
 * answers with more than the gateway's default limits: 16 MiB for a whole answer, 64 MiB for a stream.
 */
class A2aResponseSizeLimitTest {

    private static final int OVER_BODY_DEFAULT = 16 * 1024 * 1024 + 1;
    private static final long OVER_STREAM_DEFAULT = 64L * 1024 * 1024 + 1;

    private HttpServer server;
    private final AtomicInteger calls = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void aPeerReplyOverTheLimitIsRefusedAsADenyAndNotRetried() throws Exception {
        start(exchange -> {
            calls.incrementAndGet();
            byte[] body = ("{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"message\",\"parts\":[{\"kind\":"
                    + "\"text\",\"text\":\"" + "x".repeat(OVER_BODY_DEFAULT) + "\"}]}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } catch (IOException gatewayStoppedReading) {
                // expected
            }
        });
        A2aRequest request = hop("message/send");

        A2aResponse response = new A2aUpstreamConnector(RestClient.create(), A2aEndpointTransport.plaintextAllowed())
                .filter(request, r -> null);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_RESPONSE_TOO_LARGE");
        assertThat(request.getPolicyDecision()).isEqualTo("DENY");
        assertThat(calls).hasValue(1);
    }

    @Test
    void aPeerStreamOverTheLimitIsCutAsItIsRead() throws Exception {
        byte[] event = ("data: {\"result\":{\"kind\":\"status-update\",\"text\":\"" + "y".repeat(8_000) + "\"}}\n\n")
                .getBytes(StandardCharsets.UTF_8);
        long eventsToSend = OVER_STREAM_DEFAULT / event.length + 2;
        start(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (long i = 0; i < eventsToSend; i++) {
                    out.write(event);
                }
            } catch (IOException gatewayStoppedReading) {
                // expected
            }
        });

        Iterator<A2aStreamEvent> events = new A2aStreamingConnector(new A2aStreamingProperties(),
                A2aEndpointTransport.plaintextAllowed(), null, com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests()).openStream(hop("message/stream"));
        long read = 0;
        while (events.hasNext()) {
            events.next();
            read++;
        }

        // The reader sits under the wire stream, which reports the reader's failure as its own.
        assertThat(events).isInstanceOf(com.dvarahq.a2a.core.wire.A2aWireStream.class);
        assertThat(((A2aUpstreamOutcome) events).failureCode())
                .isIn(A2aUpstreamConnector.RESPONSE_TOO_LARGE, "A2A_UPSTREAM_TRUNCATED");
        assertThat(read).isLessThan(eventsToSend);
    }

    /** A workspace's own limit replaces the fleet one for its hops. */
    @Test
    void aWorkspaceLimitAppliesToThatWorkspacesHops() throws Exception {
        start(exchange -> {
            byte[] body = ("{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"message\",\"text\":\""
                    + "x".repeat(4096) + "\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } catch (IOException gatewayStoppedReading) {
                // expected
            }
        });
        A2aUpstreamConnector connector = new A2aUpstreamConnector(RestClient.create(),
                A2aEndpointTransport.plaintextAllowed(), workspaceLimits(Map.of("a2a.response-limits.max-body-bytes", 1024)));

        A2aResponse refused = connector.filter(hop("message/send"), r -> null);
        A2aRequest other = hop("message/send");
        other.setWorkspaceId("ws-2");
        A2aResponse served = connector.filter(other, r -> null);

        assertThat(refused.getErrorCode()).isEqualTo("A2A_RESPONSE_TOO_LARGE");
        assertThat(served.getHttpStatus()).isEqualTo(200);
    }

    /**
     * A stream cut at the limit ends the guarded stream with the code, even through the wrappers the streaming
     * service puts around the reader (here the session-kill guard). Before, the guard looked for the reader itself.
     */
    @Test
    void aStreamCutAtTheLimitEndsTheGuardedStreamWithItsCode() throws Exception {
        byte[] event = ("data: {\"result\":{\"kind\":\"status-update\",\"text\":\"" + "y".repeat(1000) + "\"}}\n\n")
                .getBytes(StandardCharsets.UTF_8);
        start(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 0; i < 200; i++) {
                    out.write(event);
                }
            } catch (IOException gatewayStoppedReading) {
                // expected
            }
        });
        Iterator<A2aStreamEvent> peer = new A2aStreamingConnector(new A2aStreamingProperties(),
                A2aEndpointTransport.plaintextAllowed(),
                workspaceLimits(Map.of("a2a.response-limits.max-stream-bytes", "65536")),
                com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests()).openStream(hop("message/stream"));
        Iterator<A2aStreamEvent> killGuarded = A2aSessionKillStreamGuard.guard(peer,
                new com.dvarahq.gateway.core.session.SessionKillIndex(null, java.time.Duration.ofHours(1)),
                null, "ws-1", "s-1");
        java.util.concurrent.atomic.AtomicReference<A2aGuardedSseIterator.Outcome> outcome =
                new java.util.concurrent.atomic.AtomicReference<>();
        A2aGuardedSseIterator guarded = new A2aGuardedSseIterator(killGuarded, PASS_THROUGH, "ws-1", 256, 64,
                outcome::set);

        int delivered = 0;
        while (guarded.hasNext()) {
            guarded.next();
            delivered++;
        }

        assertThat(delivered).isLessThan(200);
        assertThat(guarded.upstreamFailure()).isEqualTo("A2A_RESPONSE_TOO_LARGE");
        assertThat(outcome.get().errorCode()).isEqualTo("A2A_RESPONSE_TOO_LARGE");
    }

    private static com.dvarahq.gateway.core.net.ResponseLimitResolver workspaceLimits(Map<String, Object> metadata) {
        com.dvarahq.core.workspace.WorkspaceRepository workspaces =
                org.mockito.Mockito.mock(com.dvarahq.core.workspace.WorkspaceRepository.class);
        org.mockito.Mockito.when(workspaces.findById("ws-1")).thenReturn(java.util.Optional.of(
                com.dvarahq.core.workspace.Workspace.builder().id("ws-1").metadata(metadata).build()));
        return new com.dvarahq.gateway.core.net.ResponseLimitResolver(
                com.dvarahq.gateway.core.net.ResponseLimits.DEFAULTS, workspaces,
                com.dvarahq.gateway.core.net.ResponseLimits.A2A_KEY_PREFIX);
    }

    /** Releases every event as it comes and changes nothing. */
    private static final com.dvarahq.core.pii.PiiEnforcer PASS_THROUGH = new com.dvarahq.core.pii.PiiEnforcer() {
        @Override
        public com.dvarahq.core.model.ChatRequest enforceRequest(com.dvarahq.core.model.ChatRequest r, String t) {
            return r;
        }

        @Override
        public com.dvarahq.core.model.ChatResponse enforceResponse(com.dvarahq.core.model.ChatResponse r, String t) {
            return r;
        }

        @Override
        public com.dvarahq.core.model.ChatRequest stripForCache(com.dvarahq.core.model.ChatRequest r, String t) {
            return r;
        }

        @Override
        public com.dvarahq.core.pii.PiiAction resolvedAction(String workspaceId) {
            return com.dvarahq.core.pii.PiiAction.LOG;
        }

        @Override
        public String enforceBlob(String content, String workspaceId) {
            return content;
        }
    };

    private A2aRequest hop(String operation) {
        A2aAgent agent = A2aAgent.builder().agentId("peer").workspaceId("ws-1")
                .endpointUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a").build();
        return A2aRequest.builder().workspaceId("ws-1").targetAgentId("peer").operation(operation)
                .params(Map.of("message", Map.of("role", "user", "parts",
                        List.of(Map.of("kind", "text", "text", "hi")))))
                .resolvedAgent(agent).build();
    }

    private void start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }
}
