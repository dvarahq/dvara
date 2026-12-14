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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A streamed hop names its A2A version to the peer, and a peer that refuses that version ends the stream with
 * its own outcome, not a generic upstream error.
 */
class A2aStreamingConnectorVersionTest {

    private static Iterator<A2aStreamEvent> open(HttpServer server) {
        A2aAgent agent = A2aAgent.builder().agentId("researcher")
                .endpointUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a").build();
        return new A2aStreamingConnector(new A2aStreamingProperties(),
                com.dvarahq.gateway.core.a2a.A2aEndpointTransport.plaintextAllowed(), null,
                com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests())
                .openStream(A2aRequest.builder().resolvedAgent(agent).build());
    }

    @Test
    void theStreamIsOpenedWithThePeersVersion() throws Exception {
        AtomicReference<String> sent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            sent.set(exchange.getRequestHeaders().getFirst("A2A-Version"));
            byte[] body = "data: {\"kind\":\"message\"}\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            open(server).forEachRemaining(e -> { });
            assertThat(sent.get()).isEqualTo("0.3");
        } finally {
            server.stop(0);
        }
    }

    /**
     * A streamed hop is opened under the method's name at the peer's version: SendStreamingMessage and
     * SubscribeToTask to a 1.0 peer, message/stream and tasks/resubscribe to a 0.3 one.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "message/stream, 1.0, SendStreamingMessage", "message/stream, 0.3, message/stream",
            "tasks/resubscribe, 1.0, SubscribeToTask", "tasks/resubscribe, 0.3, tasks/resubscribe"})
    void theStreamIsOpenedWithTheMethodsNameAtThePeersVersion(String operation, String version, String name)
            throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            // An event in the peer's version's shape
            byte[] reply = ("1.0".equals(version)
                    ? "data: {\"message\":{\"messageId\":\"r1\",\"role\":\"ROLE_AGENT\",\"parts\":[]}}\n\n"
                    : "data: {\"kind\":\"message\"}\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            A2aAgent agent = A2aAgent.builder().agentId("researcher")
                    .endpointUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a").build();
            agent.setPeerProtocol(new com.dvarahq.gateway.core.a2a.A2aPeerProtocol(version, "JSONRPC", null,
                    com.dvarahq.gateway.core.a2a.A2aPeerProtocol.Source.INTERFACES, null));
            new A2aStreamingConnector(new A2aStreamingProperties(),
                    com.dvarahq.gateway.core.a2a.A2aEndpointTransport.plaintextAllowed(), null,
                    com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests())
                    .openStream(A2aRequest.builder().resolvedAgent(agent).operation(operation)
                            // Params the peer's version can carry
                            .params("message/stream".equals(operation)
                                    ? java.util.Map.of("message", java.util.Map.of("messageId", "m1", "role", "user",
                                            "parts", java.util.List.of(java.util.Map.of("text", "hi"))))
                                    : java.util.Map.of("id", "t1")).build())
                    .forEachRemaining(e -> { });

            assertThat(body.get()).contains("\"method\":\"" + name + "\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aPeerThatRefusesTheVersionEndsTheStreamWithAVersionRefusal() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            byte[] body = "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32009,\"message\":\"only 1.0\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Iterator<A2aStreamEvent> events = open(server);

            assertThat(events).isInstanceOf(A2aStreamingConnector.UpstreamFailure.class);
            assertThat(((A2aStreamingConnector.UpstreamFailure) events).errorCode())
                    .isEqualTo("A2A_PEER_VERSION_NOT_SUPPORTED");
            List<String> data = new ArrayList<>();
            events.forEachRemaining(e -> data.add(e.data()));
            assertThat(data).singleElement().asString()
                    .contains("a2a_peer_version_not_supported")
                    .contains("'researcher' does not support A2A version 0.3")
                    .doesNotContain("only 1.0");
        } finally {
            server.stop(0);
        }
    }
}
