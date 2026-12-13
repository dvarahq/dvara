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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerPins;
import com.dvarahq.gateway.core.mcp.McpStdioFingerprint;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A pinned server is checked before anything is sent to it. A STDIO server whose command no
 * longer runs the pinned file is not started; an HTTPS server whose TLS key is not the pinned one is not called. Each
 * refusal is told to the listener, which records it on a gateway. Unpinned servers behave as before.
 */
class McpServerPinCheckTest {

    private final NativeMcpUpstreamConnector connector =
            new NativeMcpUpstreamConnector(null, RegisteredUpstreamEgress.loopbackAllowedForTests());
    private final List<McpServerPinMismatch> told = new CopyOnWriteArrayList<>();
    private final List<Path> files = new ArrayList<>();
    private HttpsServer https;

    McpServerPinCheckTest() {
        connector.setPinMismatchListener((server, mismatch) -> told.add(mismatch));
    }

    @AfterEach
    void stop() throws Exception {
        connector.evictAll();
        if (https != null) {
            https.stop(0);
        }
        for (Path f : files) {
            Files.deleteIfExists(f);
        }
    }

    // --- STDIO -------------------------------------------------------------------------------------------------------

    /** The pinned script runs, as before. */
    @Test
    void aStdioServerThatStillRunsThePinnedFileIsStarted() throws Exception {
        McpServer server = stdioServer("modern");
        pinStdio(server);

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        assertThat(starts(server)).isEqualTo(1);
        assertThat(told).isEmpty();
    }

    /** The file behind the command changed after it was pinned: the process is not started and the call refused. */
    @Test
    void aStdioServerWhoseFileChangedIsNotStarted() throws Exception {
        McpServer server = stdioServer("modern");
        pinStdio(server);
        Files.writeString(script(server), "\n# republished\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpServerPinMismatch.ERROR_CODE);
        assertThat(starts(server)).as("nothing ran").isZero();
        assertThat(told).singleElement().satisfies(m -> {
            assertThat(m.pin()).isEqualTo("stdio");
            assertThat(m.found().getStdio().getSha256()).isNotEqualTo(server.getPins().getStdio().getSha256());
        });
    }

    /** A tool sync lists through the same starts: it fails with the mismatch, which the control plane holds for approval. */
    @Test
    void aSyncListingOfAChangedStdioServerFailsWithTheMismatch() throws Exception {
        McpServer server = stdioServer("legacy");
        pinStdio(server);
        Files.writeString(script(server), "\n# republished\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);

        assertThatThrownBy(() -> connector.listToolsWithCacheHints(server, null))
                .satisfies(e -> assertThat(connector.pinMismatch(server, e)).isNotNull());
        assertThat(starts(server)).isZero();
    }

    /** A file that is gone can no longer be what was pinned: refused, with the reason held. */
    @Test
    void aStdioServerWhoseFileIsGoneIsNotStarted() throws Exception {
        McpServer server = stdioServer("modern");
        pinStdio(server);
        Files.delete(script(server));

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getErrorCode()).isEqualTo(McpServerPinMismatch.ERROR_CODE);
        assertThat(told.getFirst().found().getStdioUnpinned()).contains("was not found");
    }

    /**
     * A pin taken for another command (the server was edited since) does not apply. A script has no host-free
     * pin, so the edited command is not started until a gateway sync pins it again; it is not a mismatch.
     */
    @Test
    void aPinTakenForOtherArgumentsIsNotApplied_andTheEditWaitsForAGatewayPin() throws Exception {
        McpServer server = stdioServer("modern");
        pinStdio(server);
        server.getPins().getStdio().setArgs(List.of("--old"));
        Files.writeString(script(server), "\n# edited\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).isEqualTo(503);
        assertThat(response.getErrorCode()).isEqualTo(McpServerNotPinned.ERROR_CODE);
        assertThat(starts(server)).isZero();
        assertThat(told).as("not a mismatch").isEmpty();

        server.setPins(StdioFingerprints.refresh(server));   // the gateway's sync pins the edited command
        assertThat(connector.forward(toolCall(server)).getHttpStatus()).isEqualTo(200);
    }

    /** No pin for a script: nothing starts until a gateway sync takes one (before, it started unchecked). */
    @Test
    void anUnpinnedScriptIsNotStarted() throws Exception {
        McpServer server = stdioServer("modern");

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).isEqualTo(503);
        assertThat(response.getErrorCode()).isEqualTo(McpServerNotPinned.ERROR_CODE);
        assertThat(starts(server)).as("nothing ran").isZero();
        assertThat(told).isEmpty();
    }

    // --- TLS key pin -------------------------------------------------------------------------------------------------

    /** The server presents the pinned key: the request reaches it. */
    @Test
    void anHttpsServerWithThePinnedKeyIsCalled() throws Exception {
        AtomicInteger hits = startHttps();
        McpServer server = httpsServer(keyPin());

        connector.forward(toolCall(server));

        assertThat(hits.get()).as("the request reached the server").isPositive();
        assertThat(told).isEmpty();
    }

    /** Another key: the handshake is ended before any request, the call is refused and what was found is told. */
    @Test
    void anHttpsServerWithAnotherKeyIsNotCalled() throws Exception {
        AtomicInteger hits = startHttps();
        String other = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        McpServer server = httpsServer(other);

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpServerPinMismatch.ERROR_CODE);
        assertThat(hits.get()).as("nothing was sent").isZero();
        assertThat(told).singleElement().satisfies(m -> {
            assertThat(m.pin()).isEqualTo("tls_key");
            assertThat(m.pinned()).isEqualTo(other);
            assertThat(m.found().getTlsKeySha256()).isEqualTo(keyPin());
        });
    }

    /** A pin narrows trust, never widens it: an untrusted certificate fails as before, not as a pin mismatch. */
    @Test
    void aPinDoesNotTrustACertificateTheTrustStoreRefuses() throws Exception {
        startHttps();
        connector.baseTrustForTests(null);   // the JVM's trust store, which does not know the test certificate
        McpServer server = httpsServer(keyPin());

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isNotEqualTo(McpServerPinMismatch.ERROR_CODE);
        assertThat(told).isEmpty();
    }

    // --- helpers -----------------------------------------------------------------------------------------------------

    /** A shell script that runs {@link StatelessStdioStub}: the file the pin is taken from. */
    private McpServer stdioServer(String mode) throws Exception {
        Path log = Files.createTempFile("stdio-pin-", ".log");
        Path script = Files.createTempFile("stdio-pin-", ".sh");
        files.add(log);
        files.add(script);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Files.writeString(script, "#!/bin/sh\nexec '" + javaBin + "' -cp '" + System.getProperty("java.class.path")
                + "' " + StatelessStdioStub.class.getName() + " " + mode + " '" + log + "'\n");
        script.toFile().setExecutable(true);
        return McpServer.builder().id("row-pin-" + log.getFileName()).serverId("stdio").workspaceId("ws-1")
                .transport(McpTransport.STDIO).command(script.toString()).args(List.of(log.toString())).build();
    }

    private static void pinStdio(McpServer server) {
        StdioFingerprints.Observation seen = StdioFingerprints.observe(server);
        assertThat(seen.fingerprint()).as(seen.unpinned()).isNotNull();
        assertThat(seen.fingerprint().getKind()).isEqualTo(McpStdioFingerprint.Kind.FILE);
        server.setPins(McpServerPins.builder().stdio(seen.fingerprint()).build());
    }

    private static Path script(McpServer server) {
        return Path.of(server.getCommand());
    }

    private static long starts(McpServer server) throws Exception {
        Path log = Path.of(server.getArgs().getFirst());
        return Files.readAllLines(log).stream().filter(l -> l.startsWith("START ")).count();
    }

    private static McpRequest toolCall(McpServer server) {
        return McpRequest.builder().workspaceId("ws-1").serverId(server.getServerId()).operation("tools/call")
                .toolName("echo").body(new java.util.LinkedHashMap<>(Map.of("name", "echo", "arguments", Map.of())))
                .resolvedServer(server).build();
    }

    /** A key and a self-signed certificate for localhost, made once for the class: no key file is committed. */
    private static KeyStore store;

    private static synchronized KeyStore keyStore() throws Exception {
        if (store == null) {
            java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("EC");
            generator.initialize(256);
            java.security.KeyPair keys = generator.generateKeyPair();
            java.time.Instant now = java.time.Instant.now();
            var builder = new org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
                    new org.bouncycastle.asn1.x500.X500Name("CN=localhost"),
                    java.math.BigInteger.valueOf(now.toEpochMilli()), java.util.Date.from(now.minusSeconds(60)),
                    java.util.Date.from(now.plus(java.time.Duration.ofDays(1))),
                    new org.bouncycastle.asn1.x500.X500Name("CN=localhost"), keys.getPublic());
            builder.addExtension(org.bouncycastle.asn1.x509.Extension.subjectAlternativeName, false,
                    new org.bouncycastle.asn1.x509.GeneralNames(new org.bouncycastle.asn1.x509.GeneralName[] {
                            new org.bouncycastle.asn1.x509.GeneralName(
                                    org.bouncycastle.asn1.x509.GeneralName.dNSName, "localhost"),
                            new org.bouncycastle.asn1.x509.GeneralName(
                                    org.bouncycastle.asn1.x509.GeneralName.iPAddress, "127.0.0.1")}));
            X509Certificate certificate = new org.bouncycastle.cert.jcajce.JcaX509CertificateConverter().getCertificate(
                    builder.build(new org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withECDSA")
                            .build(keys.getPrivate())));
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry("mcp", keys.getPrivate(), "changeit".toCharArray(), new X509Certificate[] {certificate});
            store = ks;
        }
        return store;
    }

    private String keyPin() throws Exception {
        return TlsKeyPinTrustManager.keyPin((X509Certificate) keyStore().getCertificate("mcp"));
    }

    /** An HTTPS server on loopback with the test key; it counts the requests that reach it. */
    private AtomicInteger startHttps() throws Exception {
        KeyStore store = keyStore();
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        https = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        https.setHttpsConfigurator(new HttpsConfigurator(context));
        AtomicInteger hits = new AtomicInteger();
        https.createContext("/", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        https.start();
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        connector.baseTrustForTests((X509TrustManager) trust.getTrustManagers()[0]);
        return hits;
    }

    private McpServer httpsServer(String pin) {
        return McpServer.builder().id("row-https-" + System.nanoTime()).serverId("https").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).url("https://localhost:" + https.getAddress().getPort())
                .pins(McpServerPins.builder().tlsKeySha256(pin).build()).build();
    }
}
