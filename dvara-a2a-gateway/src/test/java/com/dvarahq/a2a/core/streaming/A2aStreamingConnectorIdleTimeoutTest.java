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

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Iterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Against a real JDK HttpClient response: a peer that sends its headers and one event and then goes quiet
 * ends the stream after the idle timeout, instead of holding the reading thread forever.
 */
class A2aStreamingConnectorIdleTimeoutTest {

    @Test
    void aPeerThatGoesQuietAfterTheFirstEventIsClosedAfterTheIdleTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream body = exchange.getResponseBody();
            body.write("data: {\"a\":1}\n\n".getBytes(StandardCharsets.UTF_8));
            body.flush();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        try {
            A2aStreamingProperties props = new A2aStreamingProperties();
            props.setReadTimeoutSeconds(1);
            A2aAgent agent = A2aAgent.builder()
                    .endpointUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a").build();
            Iterator<A2aStreamEvent> events = new A2aStreamingConnector(props, com.dvarahq.gateway.core.a2a.A2aEndpointTransport.plaintextAllowed(),
                    null, com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests())
                    .openStream(A2aRequest.builder().resolvedAgent(agent).build());

            assertThat(events.next().data()).isEqualTo("{\"a\":1}");
            long start = System.nanoTime();
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> assertThat(events.hasNext()).isFalse());
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
