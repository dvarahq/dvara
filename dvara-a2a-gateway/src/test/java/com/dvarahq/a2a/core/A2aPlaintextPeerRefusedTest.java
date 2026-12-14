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
package com.dvarahq.a2a.core;

import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A2A requires HTTPS. A peer registered as {@code http://} carries the caller's delegated token, or the
 * workspace's stored credential, in clear text. The gateway refuses to send anything to it: no hop, no stream, no
 * Agent Card fetch. The peer is never contacted.
 */
class A2aPlaintextPeerRefusedTest {

    private static A2aAgent plaintextAgent(String url) {
        return A2aAgent.builder().id("row-1").agentId("researcher").workspaceId("t1")
                .endpointUrl(url)
                .authScheme(A2aAuthScheme.HTTP).authMode(A2aAuthMode.DELEGATED)
                .status(A2aAgentStatus.ACTIVE).build();
    }

    @Test
    void aHopToAnHttpPeerIsRefusedAndTheTokenNeverLeaves() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();   // no request expected
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());

        A2aResponse response = connector.filter(A2aRequest.builder()
                .targetAgentId("researcher").workspaceId("t1").traceId("trace-1")
                .operation("message/send")
                .params(Map.of("message", Map.of("role", "user", "parts", java.util.List.of())))
                .delegatedToken("user-obo-token")
                .resolvedAgent(plaintextAgent("http://researcher.example.com/a2a")).build(), null);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_ENDPOINT_NOT_HTTPS");
        server.verify();
    }

    @Test
    void aStreamToAnHttpPeerIsRefusedWithoutCallingIt() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/a2a", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        peer.start();
        try {
            A2aAgent agent = plaintextAgent("http://127.0.0.1:" + peer.getAddress().getPort() + "/a2a");
            Iterator<A2aStreamEvent> events = new A2aStreamingConnector(new A2aStreamingProperties())
                    .openStream(A2aRequest.builder().resolvedAgent(agent).delegatedToken("user-obo-token").build());

            assertThat(events).isInstanceOf(A2aStreamingConnector.UpstreamFailure.class);
            assertThat(((A2aStreamingConnector.UpstreamFailure) events).errorCode())
                    .isEqualTo("A2A_ENDPOINT_NOT_HTTPS");
            assertThat(events.next().data()).contains("a2a_endpoint_not_https");
            assertThat(calls).hasValue(0);
        } finally {
            peer.stop(0);
        }
    }

    @Test
    void anAgentCardRefreshFromAnHttpPeerIsRefused() {
        ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
        A2aAgentRepository agents = mock(A2aAgentRepository.class);
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId("t1").name("ci-key").status(ApiKeyStatus.ACTIVE).build()));
        when(agents.findByAgentIdAndWorkspaceId("researcher", "t1"))
                .thenReturn(Optional.of(plaintextAgent("http://researcher.example.com/a2a")));
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();   // no request expected
        DefaultA2aDiscoveryService service = new DefaultA2aDiscoveryService(
                new A2aCallerAuthenticator(apiKeys), agents, mock(A2aAuditWriter.class),
                builder.build(), new A2aDiscoveryProperties());

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", true))
                .isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode())
                .isEqualTo("A2A_ENDPOINT_NOT_HTTPS");
        server.verify();
    }
}
