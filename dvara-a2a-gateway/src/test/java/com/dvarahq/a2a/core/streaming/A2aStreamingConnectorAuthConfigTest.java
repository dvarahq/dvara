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
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aOAuthFlow;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** A streamed hop is refused for a deprecated OAuth flow before the peer is ever contacted. */
class A2aStreamingConnectorAuthConfigTest {

    @Test
    void aDeprecatedFlowEndsTheStreamWithoutCallingThePeer() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            A2aAgent agent = A2aAgent.builder()
                    .endpointUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a")
                    .authScheme(A2aAuthScheme.OAUTH2).authMode(A2aAuthMode.STORED)
                    .oauthFlow(A2aOAuthFlow.IMPLICIT).build();
            Iterator<A2aStreamEvent> events = new A2aStreamingConnector(new A2aStreamingProperties(),
                    com.dvarahq.gateway.core.a2a.A2aEndpointTransport.plaintextAllowed())
                    .openStream(A2aRequest.builder().resolvedAgent(agent).resolvedCredential("token").build());

            assertThat(events).isInstanceOf(A2aStreamingConnector.UpstreamFailure.class);
            assertThat(((A2aStreamingConnector.UpstreamFailure) events).errorCode())
                    .isEqualTo("A2A_AUTH_CONFIG_INVALID");
            assertThat(events.next().data()).contains("a2a_auth_config_invalid").contains("Implicit");
            assertThat(calls).hasValue(0);
        } finally {
            server.stop(0);
        }
    }
}
