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
import com.dvarahq.gateway.core.net.ClientCertificate;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.gateway.core.tls.TrustedCertificates;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A peer agent whose certificate comes from a private CA is reached with that agent's own trust store, and only
 * then. Certificate and host-name checks stay on, and a peer below the minimum TLS version is refused.
 *
 * <p>A real HTTPS peer on localhost with a certificate from a CA made for the test, so the JDK's own checks run.
 */
class A2aPeerTlsTest {

    private static final String ANSWER =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"message\",\"parts\":[{\"kind\":\"text\",\"text\":\"pong\"}]}}";

    /** The peers listen on loopback, which calls to registered peers refuse. */
    private static final RegisteredUpstreamEgress LOOPBACK = RegisteredUpstreamEgress.loopbackAllowedForTests();

    private static KeyPair caKeys;
    private static X509Certificate ca;

    @TempDir
    Path dir;

    private final List<HttpsServer> servers = new ArrayList<>();

    @BeforeAll
    static void makeCa() throws Exception {
        caKeys = keys();
        ca = certificate("CN=DVARA test CA", caKeys, "CN=DVARA test CA", caKeys.getPrivate(), null, true);
    }

    private SSLContext defaultBefore;

    @BeforeEach
    void keepTheDefault() throws Exception {
        defaultBefore = SSLContext.getDefault();
    }

    @AfterEach
    void stop() {
        servers.forEach(s -> s.stop(0));
        SSLContext.setDefault(defaultBefore);
    }

    /**
     * A peer with no trust store of its own trusts a CA that {@code dvara.tls.trusted-certificates} added, as
     * the rest of the JVM does. The hop built its context from the trust store files and missed it.
     */
    @Test
    void aPeerWithNoTrustStoreOfItsOwnTrustsTheCaFromTheSetting() throws Exception {
        A2aAgent agent = agent("ehr-agent", "ws-1", peer("localhost", new String[] {"TLSv1.3", "TLSv1.2"}));

        A2aResponse before = hop(new A2aPeerTls(new A2aTlsProperties(), LOOPBACK), agent);
        trustTheCa(pemCa());
        A2aResponse after = hop(new A2aPeerTls(new A2aTlsProperties(), LOOPBACK), agent);

        assertThat(before.getErrorCode()).as("control: the CA is not the JVM's own").isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(after.getHttpStatus()).isEqualTo(200);
        assertThat(after.getBody().toString()).contains("pong");
    }

    /** The same with a client certificate on the handshake: the server is checked against the CA too. */
    @Test
    void aPeerWithAClientCertificateAndNoTrustStoreOfItsOwnTrustsTheCaFromTheSetting() throws Exception {
        TestPki.Issued serverCa = TestPki.ca("Company CA");
        TestPki.Issued clientCa = TestPki.ca("Client CA");
        TestPki.Issued client = TestPki.leaf("gateway", clientCa);
        HttpsServer server = TestPki.mtlsServer(serverCa, clientCa, "/a2a", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        }, subject -> { });
        servers.add(server);
        A2aAgent agent = agent("ehr-agent", "ws-1", server.getAddress().getPort());
        var certificate = ClientCertificate.parse(
                TestPki.pem(client.keys().getPrivate(), client.cert()));
        Path ca = Files.writeString(dir.resolve("company-ca.pem"), TestPki.pemCertificates(List.of(serverCa.cert())));

        // One address, the one the server listens on: with two, a failed handshake on the first is reported as the
        // second's "connection refused".
        RegisteredUpstreamEgress egress = LOOPBACK.resolvedBy(host -> new InetAddress[] {
                server.getAddress().getAddress()});

        Throwable before = catchThrowable(() -> get(
                new A2aPeerTls(new A2aTlsProperties(), egress), agent, certificate));
        trustTheCa(ca);
        int after = get(new A2aPeerTls(new A2aTlsProperties(), egress), agent, certificate);

        assertThat(before).as("control").hasStackTraceContaining("PKIX path building failed");
        assertThat(after).isEqualTo(200);
    }

    private static int get(A2aPeerTls tls, A2aAgent agent, ClientCertificate certificate)
            throws Exception {
        try (var response = tls.requestFactory(agent, certificate, Duration.ofSeconds(5), Duration.ofSeconds(5))
                .createRequest(URI.create(agent.getEndpointUrl()), HttpMethod.GET)
                .execute()) {
            return response.getStatusCode().value();
        }
    }

    /** What the gateway does at start-up when {@code dvara.tls.trusted-certificates} names {@code ca}. */
    private static void trustTheCa(Path ca) {
        new TrustedCertificates().postProcessEnvironment(
                new MockEnvironment().withProperty(
                        TrustedCertificates.PROPERTY, ca.toString()), null);
    }

    @Test
    void aHopToAPrivateCaPeerFailsWithoutItsTrustStoreAndSucceedsWithIt() throws Exception {
        int port = peer("localhost", new String[] {"TLSv1.3", "TLSv1.2"});
        A2aAgent agent = agent("ehr-agent", "ws-1", port);

        A2aResponse without = hop(new A2aPeerTls(new A2aTlsProperties(), LOOPBACK), agent);
        A2aResponse with = hop(new A2aPeerTls(trust("ehr-agent", null, pemCa()), LOOPBACK), agent);

        assertThat(without.getErrorCode()).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(with.getHttpStatus()).isEqualTo(200);
        assertThat(with.getBody().toString()).contains("pong");
    }

    @Test
    void theTrustStoreIsOnlyForItsAgent() throws Exception {
        int port = peer("localhost", new String[] {"TLSv1.3"});
        A2aPeerTls tls = new A2aPeerTls(trust("ehr-agent", "ws-1", pemCa()), LOOPBACK);

        assertThat(hop(tls, agent("other-agent", "ws-1", port)).getErrorCode()).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(hop(tls, agent("ehr-agent", "ws-2", port)).getErrorCode())
                .as("the same agent id in another workspace").isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(hop(tls, agent("ehr-agent", "ws-1", port)).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void theHostNameIsCheckedEvenWithTheAgentsTrustStore() throws Exception {
        int port = peer("peer.internal.example", new String[] {"TLSv1.3"});

        A2aResponse response = hop(new A2aPeerTls(trust("ehr-agent", null, pemCa()), LOOPBACK), agent("ehr-agent", "ws-1", port));

        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
    }

    @Test
    void aPeerBelowTheMinimumVersionIsRefused() throws Exception {
        int port = peer("localhost", new String[] {"TLSv1.2"});
        A2aAgent agent = agent("ehr-agent", "ws-1", port);
        A2aTlsProperties tls12 = trust("ehr-agent", null, pemCa());
        tls12.setMinVersion("TLSv1.2");

        assertThat(hop(new A2aPeerTls(trust("ehr-agent", null, pemCa()), LOOPBACK), agent).getErrorCode())
                .as("TLS 1.3 by default, as on the LLM plane").isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(hop(new A2aPeerTls(tls12, LOOPBACK), agent).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aStreamUsesTheAgentsTrustStore() throws Exception {
        int port = peer("localhost", new String[] {"TLSv1.3"});
        A2aAgent agent = agent("ehr-agent", "ws-1", port);
        A2aStreamingConnector connector = new A2aStreamingConnector(new A2aStreamingProperties(),
                A2aEndpointTransport.httpsOnly());
        connector.setPeerTls(new A2aPeerTls(trust("ehr-agent", null, pemCa()), LOOPBACK));

        Iterator<A2aStreamEvent> events = connector.openStream(request(agent));

        assertThat(events.hasNext()).isTrue();
        assertThat(events.next().data()).contains("pong").doesNotContain("a2a_upstream");
    }

    @Test
    void aPkcs12TrustStoreWithoutTheJvmTrustIsRead() throws Exception {
        int port = peer("localhost", new String[] {"TLSv1.3"});
        Path p12 = dir.resolve("ehr.p12");
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("ca", ca);
        try (OutputStream out = new FileOutputStream(p12.toFile())) {
            store.store(out, "changeit".toCharArray());
        }
        A2aTlsProperties props = trust("ehr-agent", null, p12);
        props.getAgents().get("ehr-agent").setTrustStorePassword("changeit");
        props.getAgents().get("ehr-agent").setIncludeJvmTrust(false);

        assertThat(hop(new A2aPeerTls(props, LOOPBACK), agent("ehr-agent", "ws-1", port)).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aTrustStoreThatCannotBeReadStopsStartupNamingTheAgent() {
        assertThatThrownBy(() -> new A2aPeerTls(trust("ehr-agent", null, dir.resolve("missing.pem")), LOOPBACK))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ehr-agent").hasMessageContaining("missing.pem");
        A2aTlsProperties bad = new A2aTlsProperties();
        bad.setMinVersion("TLSv1.1");
        assertThatThrownBy(() -> new A2aPeerTls(bad, LOOPBACK)).hasMessageContaining("TLSv1.2 or TLSv1.3");
    }

    // ------------------------------------------------------------------ helpers

    private A2aResponse hop(A2aPeerTls tls, A2aAgent agent) {
        A2aUpstreamConnector connector = new A2aUpstreamConnector(
                RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                A2aEndpointTransport.httpsOnly());
        connector.setPeerTls(tls, Duration.ofSeconds(5), Duration.ofSeconds(5));
        return connector.filter(request(agent), r -> {
            throw new AssertionError("the connector is the end of the chain");
        });
    }

    private static A2aRequest request(A2aAgent agent) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "text", "text", "ping")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        A2aRequest request = A2aRequest.builder().workspaceId(agent.getWorkspaceId())
                .targetAgentId(agent.getAgentId()).operation("message/send").params(params).traceId("tr-3086").build();
        request.setResolvedAgent(agent);
        return request;
    }

    private static A2aAgent agent(String id, String workspaceId, int port) {
        return A2aAgent.builder().agentId(id).workspaceId(workspaceId)
                .endpointUrl("https://localhost:" + port + "/a2a")
                .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build();
    }

    private A2aTlsProperties trust(String agentId, String workspaceId, Path store) {
        A2aTlsProperties props = new A2aTlsProperties();
        A2aTlsProperties.AgentTrust trust = new A2aTlsProperties.AgentTrust();
        trust.setTrustStorePath(store.toString());
        trust.setWorkspaceId(workspaceId);
        props.getAgents().put(agentId, trust);
        return props;
    }

    private Path pemCa() throws Exception {
        Path pem = dir.resolve("ca.pem");
        if (!Files.exists(pem)) {
            Files.writeString(pem, "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(ca.getEncoded())
                    + "\n-----END CERTIFICATE-----\n");
        }
        return pem;
    }

    /** An HTTPS peer on localhost whose certificate, issued by the test CA, names {@code host}. */
    private int peer(String host, String[] protocols) throws Exception {
        KeyPair keys = keys();
        X509Certificate cert = certificate("CN=" + host, keys, "CN=DVARA test CA", caKeys.getPrivate(), host, false);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("peer", keys.getPrivate(), new char[0], new X509Certificate[] {cert, ca});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);

        HttpsServer server = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters params) {
                var p = context.getDefaultSSLParameters();
                p.setProtocols(protocols);
                params.setSSLParameters(p);
            }
        });
        server.createContext("/a2a", exchange -> {
            boolean stream = String.valueOf(exchange.getRequestHeaders().getFirst("Accept")).contains("event-stream");
            byte[] body = (stream ? "data: " + ANSWER + "\n\n" : ANSWER).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        servers.add(server);
        return server.getAddress().getPort();
    }

    private static KeyPair keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(256);
        return g.generateKeyPair();
    }

    private static X509Certificate certificate(String subject, KeyPair keys, String issuer, PrivateKey signer,
                                               String dnsName, boolean isCa) throws Exception {
        Instant now = Instant.now();
        var builder = new JcaX509v3CertificateBuilder(new X500Name(issuer), BigInteger.valueOf(now.toEpochMilli()),
                Date.from(now.minusSeconds(60)), Date.from(now.plus(Duration.ofDays(1))), new X500Name(subject),
                keys.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(isCa));
        if (dnsName != null) {
            builder.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(new GeneralName(GeneralName.dNSName, dnsName)));
        }
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(signer)));
    }
}
