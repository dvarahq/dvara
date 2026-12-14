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
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Against a real JDK HttpClient response: a peer that answers a streamed hop with a redirect is an
 * upstream failure the stream ends with, not an empty stream that reads as a hop with nothing to say.
 */
class A2aStreamingConnectorRedirectTest {

    @Test
    void aPeerAnsweringARedirectEndsTheStreamWithARedirectFailure() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            A2aAgent agent = A2aAgent.builder()
                    .endpointUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a").build();
            Iterator<A2aStreamEvent> events = new A2aStreamingConnector(new A2aStreamingProperties(),
                    com.dvarahq.gateway.core.a2a.A2aEndpointTransport.plaintextAllowed(), null,
                    com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests())
                    .openStream(A2aRequest.builder().resolvedAgent(agent).build());

            assertThat(events).isInstanceOf(A2aStreamingConnector.UpstreamFailure.class);
            assertThat(((A2aStreamingConnector.UpstreamFailure) events).errorCode())
                    .isEqualTo("A2A_UPSTREAM_REDIRECT");
            List<String> data = new ArrayList<>();
            events.forEachRemaining(e -> data.add(e.data()));
            assertThat(data).singleElement().asString()
                    .contains("a2a_upstream_redirect")
                    .doesNotContain("169.254");
        } finally {
            server.stop(0);
        }
    }
}
