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
 * A streamed hop is sent as {@code application/json} (the JSON-RPC binding) and asks for an event stream. A
 * 2xx answer that is not an event stream ends the stream with its own outcome instead of being read as one.
 */
class A2aStreamingConnectorMediaTypeTest {

    private static Iterator<A2aStreamEvent> open(HttpServer server) {
        A2aAgent agent = A2aAgent.builder().agentId("researcher")
                .endpointUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a").build();
        return new A2aStreamingConnector(new A2aStreamingProperties(),
                com.dvarahq.gateway.core.a2a.A2aEndpointTransport.plaintextAllowed(), null,
                com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests())
                .openStream(A2aRequest.builder().resolvedAgent(agent).build());
    }

    private static HttpServer peer(String contentType, String body, AtomicReference<String[]> seen) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            if (seen != null) {
                seen.set(new String[] {exchange.getRequestHeaders().getFirst("Content-Type"),
                        exchange.getRequestHeaders().getFirst("Accept")});
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static List<String> drain(Iterator<A2aStreamEvent> events) {
        List<String> data = new ArrayList<>();
        events.forEachRemaining(e -> data.add(e.data()));
        return data;
    }

    @Test
    void theStreamIsSentAsJsonAndAsksForAnEventStream() throws Exception {
        AtomicReference<String[]> seen = new AtomicReference<>();
        HttpServer server = peer("text/event-stream;charset=UTF-8", "data: {\"kind\":\"message\"}\n\n", seen);
        try {
            List<String> data = drain(open(server));
            assertThat(seen.get()[0]).startsWith("application/json");
            assertThat(seen.get()[1]).isEqualTo("text/event-stream");
            assertThat(data).contains("{\"kind\":\"message\"}");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anAnswerThatIsNotAStreamEndsItNamingTheType() throws Exception {
        HttpServer server = peer("text/html", "<html>login</html>", null);
        try {
            Iterator<A2aStreamEvent> events = open(server);

            assertThat(events).isInstanceOf(A2aStreamingConnector.UpstreamFailure.class);
            assertThat(((A2aStreamingConnector.UpstreamFailure) events).errorCode())
                    .isEqualTo("A2A_UPSTREAM_CONTENT_TYPE");
            assertThat(drain(events)).singleElement().asString()
                    .contains("a2a_upstream_content_type")
                    .contains("answered text/html, not an event stream")
                    .doesNotContain("login");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aJsonRpcErrorInPlaceOfAStreamIsAnUpstreamErrorWithoutThePeersText() throws Exception {
        HttpServer server = peer("application/a2a+json",
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"error\":{\"code\":-32001,\"message\":\"secret detail\"}}", null);
        try {
            Iterator<A2aStreamEvent> events = open(server);

            assertThat(((A2aStreamingConnector.UpstreamFailure) events).errorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
            assertThat(drain(events)).singleElement().asString()
                    .contains("a JSON-RPC error instead of a stream").doesNotContain("secret detail")
                    // The peer's code is kept, so the caller gets TaskNotFoundError, not -32000
                    .contains("\"upstream\":{\"code\":-32001");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aVersionRefusalInPlaceOfAStreamIsAVersionRefusal() throws Exception {
        HttpServer server = peer("application/json",
                "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32009,\"message\":\"only 1.0\"}}", null);
        try {
            Iterator<A2aStreamEvent> events = open(server);

            assertThat(((A2aStreamingConnector.UpstreamFailure) events).errorCode())
                    .isEqualTo("A2A_PEER_VERSION_NOT_SUPPORTED");
        } finally {
            server.stop(0);
        }
    }
}
