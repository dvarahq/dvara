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
package com.dvarahq.a2a.core.tls;

import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.net.EgressGuardedHttp;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Calls to a registered A2A peer check the address they connect to. A peer name that passed the URL check
 * when the agent was saved, but resolves to loopback, link-local or cloud metadata, the any-address or multicast for
 * the call itself (DNS rebinding), is refused before any connection: hops, streams and Agent Card reads. The caller
 * gets the plane's unreachable-peer error, naming no address; the stored credential is never sent.
 */
class A2aPeerRebindingTest {

    private ServerSocket listener;
    private final AtomicInteger connections = new AtomicInteger();
    private Thread acceptor;
    private HttpServer peer;

    /** A loopback listener that counts connections; a refused call must never reach it. */
    @BeforeEach
    void listen() throws Exception {
        listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        listener.setSoTimeout(200);
        acceptor = Thread.ofVirtual().start(() -> {
            while (!listener.isClosed()) {
                try (var ignored = listener.accept()) {
                    connections.incrementAndGet();
                } catch (SocketTimeoutException again) {
                    // keep listening
                } catch (Exception closed) {
                    return;
                }
            }
        });
    }

    @AfterEach
    void close() throws Exception {
        listener.close();
        acceptor.join(1000);
        if (peer != null) {
            peer.stop(0);
        }
    }

    /** What a connector logged while {@code call} ran: a refusal is told apart from an ordinary failure only there. */
    private static List<String> logged(Class<?> connector, Runnable call) {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(connector);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            call.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
    }

    private static RegisteredUpstreamEgress answering(String address) throws UnknownHostException {
        InetAddress resolved = InetAddress.getByName(address);
        return RegisteredUpstreamEgress.STANDARD.resolvedBy(host -> new InetAddress[] {resolved});
    }

    private A2aAgent agent(String host) {
        return A2aAgent.builder().agentId("ehr-agent").workspaceId("ws-1")
                .endpointUrl("https://" + host + ":" + listener.getLocalPort() + "/a2a")
                .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build();
    }

    private static A2aResponse hop(A2aPeerTls tls, A2aAgent agent, A2aEndpointTransport transport) {
        A2aUpstreamConnector connector = new A2aUpstreamConnector(
                RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(), transport);
        connector.setPeerTls(tls, Duration.ofSeconds(2), Duration.ofSeconds(2));
        return connector.filter(request(agent), r -> {
            throw new AssertionError("the connector is the end of the chain");
        });
    }

    private static A2aRequest request(A2aAgent agent) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "text", "text", "ping")));
        A2aRequest request = A2aRequest.builder().workspaceId(agent.getWorkspaceId())
                .targetAgentId(agent.getAgentId()).operation("message/send")
                .params(new LinkedHashMap<>(Map.of("message", message))).traceId("tr-3366").build();
        request.setResolvedAgent(agent);
        return request;
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "169.254.169.254", "100.100.100.200", "0.0.0.0", "::1", "fd00:ec2::254"})
    void aHopToANameThatResolvesToAnAlwaysBlockedAddressIsRefused(String address) throws Exception {
        A2aPeerTls tls = new A2aPeerTls(new A2aTlsProperties(), answering(address));
        A2aResponse[] answer = new A2aResponse[1];

        List<String> log = logged(A2aUpstreamConnector.class,
                () -> answer[0] = hop(tls, agent("peer.rebind.test"), A2aEndpointTransport.httpsOnly()));

        A2aResponse response = answer[0];
        assertThat(log).anySatisfy(line -> assertThat(line).startsWith("A2A upstream refused: agent=ehr-agent")
                .endsWith("its host resolves to a private or reserved network address"));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(response.getErrorMessage()).isEqualTo("Upstream agent unreachable");
        assertThat(connections).hasValue(0);
    }

    @Test
    void aStreamToANameThatResolvesToTheMetadataAddressIsRefused() throws Exception {
        A2aStreamingConnector connector = new A2aStreamingConnector(new A2aStreamingProperties(),
                A2aEndpointTransport.httpsOnly());
        connector.setPeerTls(new A2aPeerTls(new A2aTlsProperties(), answering("169.254.169.254")));

        List<Iterator<A2aStreamEvent>> opened = new java.util.ArrayList<>();
        List<String> log = logged(A2aStreamingConnector.class,
                () -> opened.add(connector.openStream(request(agent("peer.rebind.test")))));
        Iterator<A2aStreamEvent> events = opened.get(0);

        assertThat(log).anySatisfy(line -> assertThat(line).startsWith("A2A upstream stream refused"));
        assertThat(events).isInstanceOf(A2aStreamingConnector.UpstreamFailure.class);
        assertThat(((A2aStreamingConnector.UpstreamFailure) events).errorCode()).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(events.next().data()).contains("Upstream agent unreachable").doesNotContain("169.254");
        assertThat(connections).hasValue(0);
    }

    /** The stream connector's own client (no peer TLS set) checks the address too. */
    @Test
    void aStreamWithoutPeerTlsIsRefusedToo() throws Exception {
        A2aStreamingConnector connector = new A2aStreamingConnector(new A2aStreamingProperties(),
                A2aEndpointTransport.httpsOnly(), null, answering("169.254.169.254"));

        List<Iterator<A2aStreamEvent>> opened = new java.util.ArrayList<>();
        List<String> log = logged(A2aStreamingConnector.class,
                () -> opened.add(connector.openStream(request(agent("peer.rebind.test")))));

        assertThat(log).anySatisfy(line -> assertThat(line).startsWith("A2A upstream stream refused"));
        assertThat(((A2aStreamingConnector.UpstreamFailure) opened.get(0)).errorCode())
                .isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(connections).hasValue(0);
    }

    /** Agent Card reads go through the same peer clients. */
    @Test
    void anAgentCardReadIsRefused() throws Exception {
        A2aPeerTls tls = new A2aPeerTls(new A2aTlsProperties(), answering("169.254.169.254"));
        RestClient cards = RestClient.builder()
                .requestFactory(tls.requestFactory(agent("peer.rebind.test"), Duration.ofSeconds(2),
                        Duration.ofSeconds(2))).build();

        Throwable failure = catchThrowable(() -> cards.get()
                .uri("https://peer.rebind.test:" + listener.getLocalPort() + "/.well-known/agent-card.json")
                .retrieve().toBodilessEntity());

        assertThat(EgressGuardedHttp.refused(failure)).as("%s", failure).isTrue();
        assertThat(connections).hasValue(0);
    }

    /** The shipped peer TLS (no bean, as in an application) refuses a literal loopback peer at connect time. */
    @Test
    void theShippedPeerTlsRefusesLoopback() {
        A2aResponse[] answer = new A2aResponse[1];
        List<String> log = logged(A2aUpstreamConnector.class, () -> answer[0] = hop(
                new A2aPeerTls(new A2aTlsProperties()), agent("127.0.0.1"), A2aEndpointTransport.httpsOnly()));

        assertThat(log).anySatisfy(line -> assertThat(line).startsWith("A2A upstream refused"));
        assertThat(answer[0].getErrorCode()).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(connections).hasValue(0);
    }

    /** Control: private networks are allowed for registered peers, so a private answer is tried, not refused. */
    @Test
    void aPrivateAnswerIsTried_notRefused() throws Exception {
        A2aPeerTls tls = new A2aPeerTls(new A2aTlsProperties(), answering("10.255.255.1"));
        EgressGuardedHttp http = tls.httpClient(agent("peer.rebind.test"), Duration.ofMillis(200),
                Duration.ofMillis(200));

        Throwable failure = catchThrowable(() -> http.client().execute(
                new org.apache.hc.client5.http.classic.methods.HttpGet("https://peer.rebind.test/a2a"),
                response -> response.getCode()));

        assertThat(EgressGuardedHttp.refused(failure)).as("tried, so it failed some other way: %s", failure).isFalse();
    }

    /** Control: an address the check allows is reached, and the hop answers. */
    @Test
    void anAllowedAddressIsReached() throws Exception {
        peer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        peer.createContext("/a2a", exchange -> {
            byte[] body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"message\",\"parts\":[]}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        peer.start();
        InetAddress loopback = InetAddress.getLoopbackAddress();
        A2aPeerTls tls = new A2aPeerTls(new A2aTlsProperties(),
                RegisteredUpstreamEgress.loopbackAllowedForTests().resolvedBy(host -> new InetAddress[] {loopback}));
        A2aAgent agent = A2aAgent.builder().agentId("ehr-agent").workspaceId("ws-1")
                .endpointUrl("http://peer.rebind.test:" + peer.getAddress().getPort() + "/a2a")
                .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build();

        A2aResponse response = hop(tls, agent, A2aEndpointTransport.plaintextAllowed());

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getErrorCode()).isNull();
    }
}
