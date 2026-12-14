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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigner;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKey;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A peer's jku is fetched only for an agent the operator allowed it for, only on the registered endpoint's
 * origin, and only through the egress check.
 */
class A2aCardKeySetsTest {

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();
    private String jwks;

    @BeforeEach
    void start() throws Exception {
        A2aCardSigningKey key = A2aCardSigner.generate("peer-password-for-the-test", "o", Instant.now());
        jwks = com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(A2aCardSigner.jwks(List.of(key)));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/.well-known/jwks.json", exchange -> {
            hits.incrementAndGet();
            byte[] body = jwks.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var o = exchange.getResponseBody()) {
                o.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String origin() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private A2aAgent agent(boolean allowed) {
        return A2aAgent.builder().agentId("peer").endpointUrl(origin() + "/a2a").cardKeySetFetch(allowed).build();
    }

    @Test
    void notAllowed_meansNoSource() {
        A2aCardKeySets keySets = new A2aCardKeySets(RegisteredUpstreamEgress.loopbackAllowedForTests(),
                Duration.ofSeconds(2), null);
        assertThat(keySets.sourceFor(agent(false))).isNull();
        assertThat(hits).hasValue(0);
    }

    @Test
    void allowed_fetchesTheKeySetOnTheEndpointsOrigin_andKeepsIt() {
        A2aCardKeySets keySets = new A2aCardKeySets(RegisteredUpstreamEgress.loopbackAllowedForTests(),
                Duration.ofSeconds(2), null);
        var source = keySets.sourceFor(agent(true));
        var answer = source.fetch(origin() + "/.well-known/jwks.json");
        assertThat(answer.refusal()).isNull();
        assertThat(answer.keys().getKeys()).hasSize(1);
        source.fetch(origin() + "/.well-known/jwks.json");
        assertThat(hits).as("kept for five minutes").hasValue(1);
    }

    @Test
    void aJkuOnAnotherOriginIsRefused_beforeAnythingIsSent() {
        A2aCardKeySets keySets = new A2aCardKeySets(RegisteredUpstreamEgress.loopbackAllowedForTests(),
                Duration.ofSeconds(2), null);
        var source = keySets.sourceFor(agent(true));
        assertThat(source.fetch("https://attacker.example/jwks.json").refusal())
                .contains("registered endpoint's scheme, host and port");
        assertThat(source.fetch("http://localhost:" + server.getAddress().getPort() + "/.well-known/jwks.json")
                .refusal()).as("another host name is another origin").isNotNull();
        assertThat(source.fetch(origin() + "/.well-known/jwks.json#frag").refusal()).isNotNull();
        assertThat(hits).hasValue(0);
    }

    /** The standard egress check refuses loopback: the jku is refused at connect time, and nothing is read. */
    @Test
    void anAddressTheEgressCheckRefusesIsNotFetched() {
        A2aCardKeySets keySets = new A2aCardKeySets(RegisteredUpstreamEgress.STANDARD, Duration.ofSeconds(2), null);
        var answer = keySets.sourceFor(agent(true)).fetch(origin() + "/.well-known/jwks.json");
        assertThat(answer.keys()).isNull();
        assertThat(answer.refusal()).contains("egress check");
        assertThat(hits).hasValue(0);
    }
}
