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

import com.dvarahq.a2a.core.filter.A2aAuditFilter;
import com.dvarahq.a2a.core.filter.A2aRegistryFilter;
import com.dvarahq.a2a.core.routing.A2aRuntimeRouter;
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.streaming.DefaultA2aStreamingService;
import com.dvarahq.a2a.core.tasks.DefaultA2aTaskService;
import com.dvarahq.a2a.core.tls.A2aPeerTls;
import com.dvarahq.a2a.core.tls.A2aTlsProperties;
import com.dvarahq.a2a.core.tls.TestPki;
import com.dvarahq.a2a.core.upstream.A2aClientCertificates;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver;
import com.dvarahq.gateway.core.a2a.routing.A2aServingRuntime;
import com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeLookup;
import com.dvarahq.gateway.core.net.ClientCertificate;
import com.dvarahq.gateway.core.net.GatewayClientIdentity;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A hop to an agent that an AgentRun runtime serves (the config bundle names the runtime) presents the
 * gateway's own enrolment certificate, on every hop path, against a real HTTPS peer on localhost that, like a runtime
 * set to accept calls only through a gateway, refuses any handshake without a client certificate from the control plane's
 * CA. The hop records the certificate's fingerprint and that it was the gateway's, a renewed certificate is presented
 * on the next hop, and an agent no runtime serves, a gateway not enrolled or a certificate out of its dates presents
 * none. An agent with its own mutual-TLS credential keeps presenting that.
 */
class A2aGatewayEnrolmentCertificateEndToEndTest {

    private static final String WORKSPACE = "t1";
    private static final String REF = "researcher-client-cert";
    private static final String RUNTIME = "aw-shared-1";

    private static final PiiEnforcer PASS_THROUGH = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public String enforceBlob(String content, String workspaceId) { return content; }
    };

    private static TestPki.Issued serverCa;
    private static TestPki.Issued controlPlaneCa;
    private static TestPki.Issued otherCa;

    @TempDir
    Path dir;

    private HttpsServer peer;
    /** The subject of the client certificate on each request the peer answered, in order. */
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final Map<String, String> owned = new ConcurrentHashMap<>();
    /** The gateway's enrolment certificate as the enrolment holds it; null while not enrolled. */
    private final AtomicReference<ClientCertificate> enrolled = new AtomicReference<>();

    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aHopRepository hops = mock(A2aHopRepository.class);
    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final AuditWriter refusals = mock(AuditWriter.class);
    private final A2aCallerAuthenticator authenticator = mock(A2aCallerAuthenticator.class);
    private final A2aPolicyEngine policy = mock(A2aPolicyEngine.class);

    private A2aAuthScheme scheme = A2aAuthScheme.HTTP;
    private boolean servedByRuntime = true;
    private String peerVersion = "0.3";
    private String binding = "JSONRPC";
    private A2aPeerTls peerTls;
    private A2aClientCertificates certificates;
    private A2aRuntimeRouter router;

    @BeforeAll
    static void makeCas() throws Exception {
        serverCa = TestPki.ca("Runtime server CA");
        controlPlaneCa = TestPki.ca("Control plane CA");
        otherCa = TestPki.ca("Someone else's CA");
    }

    @BeforeEach
    void startPeer() throws Exception {
        peer = TestPki.mtlsServer(serverCa, controlPlaneCa, "/a2a", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean v1 = "1.0".equals(peerVersion);
            boolean rest = !body.contains("\"jsonrpc\"");
            String path = exchange.getRequestURI().getPath();
            boolean stream = body.contains("\"method\":\"message/stream\"")
                    || body.contains("\"method\":\"tasks/resubscribe\"")
                    || body.contains("\"method\":\"SendStreamingMessage\"")
                    || body.contains("\"method\":\"SubscribeToTask\"")
                    || path.endsWith(":stream") || path.endsWith(":subscribe");
            boolean send = body.contains("\"method\":\"message/") || body.contains("\"method\":\"SendMessage\"")
                    || body.contains("\"method\":\"SendStreamingMessage\"") || path.contains("/message:");
            String message = v1
                    ? "{\"message\":{\"messageId\":\"r1\",\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"ok\"}]}}"
                    : "{\"kind\":\"message\",\"messageId\":\"r1\",\"role\":\"agent\",\"parts\":[{\"kind\":\"text\",\"text\":\"ok\"}]}";
            String task = v1
                    ? "{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}"
                    : "{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"kind\":\"task\",\"status\":{\"state\":\"completed\"}}";
            String result = send ? message : (v1 && stream ? "{\"task\":" + task + "}" : task);
            String answer = rest ? result : "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + result + "}";
            byte[] reply;
            if (stream) {
                reply = ("data: " + answer + "\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            } else {
                reply = answer.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        }, seen::add);

        Path trust = dir.resolve("peer-ca.pem");
        Files.writeString(trust, TestPki.pemCertificates(List.of(serverCa.cert())));
        A2aTlsProperties props = new A2aTlsProperties();
        A2aTlsProperties.AgentTrust agentTrust = new A2aTlsProperties.AgentTrust();
        agentTrust.setTrustStorePath(trust.toString());
        props.getAgents().put("researcher", agentTrust);
        peerTls = new A2aPeerTls(props, RegisteredUpstreamEgress.loopbackAllowedForTests());
        GatewayClientIdentity identity = enrolled::get;
        certificates = new A2aClientCertificates(refusals, Clock.systemUTC(), identity);
        enrolled.set(issued("gateway:default", controlPlaneCa));
        owned.put(REF, "a-bearer-credential");

        when(agents.findByAgentIdAndWorkspaceId("researcher", WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().id("row-1").agentId("researcher").workspaceId(WORKSPACE)
                        .endpointUrl(endpoint()).authScheme(scheme).authMode(A2aAuthMode.STORED)
                        .managedBy(servedByRuntime ? A2aAgent.MANAGED_BY_AGENTWORKS : null)
                        .servingRuntimes(servedByRuntime ? List.of(new A2aServingRuntime(RUNTIME, endpoint(), false))
                                : null)
                        .credentialRef(REF).status(A2aAgentStatus.ACTIVE).build()));
        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId(WORKSPACE).name("ci-key").build());
        when(policy.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
        router = new A2aRuntimeRouter(null, taskId -> new A2aTaskRuntimeLookup.Held(RUNTIME));
        A2aPeerProtocols protocols = peerProtocols();
        router.setOnCopy(copy -> copy.setPeerProtocol(protocols.choose(copy)));
    }

    @AfterEach
    void stopPeer() {
        peer.stop(0);
    }

    private String endpoint() {
        return "https://localhost:" + peer.getAddress().getPort() + "/a2a";
    }

    private static ClientCertificate issued(String cn, TestPki.Issued ca) throws Exception {
        TestPki.Issued leaf = TestPki.leaf(cn, ca);
        return ClientCertificate.parse(TestPki.pem(leaf.keys().getPrivate(), leaf.cert()));
    }

    // ---- the gateway, wired as in production but with the peer on loopback ----

    private WorkspaceCredentialResolver ownedCredentials() {
        return new WorkspaceCredentialResolver() {
            @Override public Optional<String> resolveOwned(String workspaceId, String secretKey) {
                return WORKSPACE.equals(workspaceId) ? Optional.ofNullable(owned.get(secretKey)) : Optional.empty();
            }
            @Override public boolean owns(String workspaceId, String secretKey) {
                return WORKSPACE.equals(workspaceId) && owned.containsKey(secretKey);
            }
        };
    }

    private A2aPeerProtocols peerProtocols() {
        A2aPeerProtocols.CardSource cards = new A2aPeerProtocols.CardSource(a -> null, a -> new A2aPeerProtocols.PeerCard(
                Map.of("supportedInterfaces", List.of(Map.of("url", endpoint(), "protocolBinding", binding,
                        "protocolVersion", peerVersion))), Instant.now()));
        return new A2aPeerProtocols(new A2aProtocolVersions(true), cards, 1);
    }

    private A2aUpstreamConnector upstream() {
        A2aUpstreamConnector connector = new A2aUpstreamConnector(
                RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                A2aEndpointTransport.httpsOnly());
        connector.setPeerTls(peerTls, Duration.ofSeconds(5), Duration.ofSeconds(5));
        return connector;
    }

    private A2aStreamingConnector streamingConnector() {
        A2aStreamingConnector connector = new A2aStreamingConnector(new A2aStreamingProperties(),
                A2aEndpointTransport.httpsOnly(), null, RegisteredUpstreamEgress.loopbackAllowedForTests());
        connector.setPeerTls(peerTls);
        return connector;
    }

    private DefaultA2aGatewayService sendChain() {
        A2aRegistryFilter registry = new A2aRegistryFilter(agents, mock(SecretProvider.class));
        registry.setOwnedCredentials(ownedCredentials());
        registry.setPeerProtocols(peerProtocols());
        registry.setClientCertificates(certificates);
        registry.setRouter(router);
        return new DefaultA2aGatewayService(List.of(new A2aAuditFilter(audit, hops), registry, upstream()));
    }

    private DefaultA2aTaskService taskService() {
        DefaultA2aTaskService service = new DefaultA2aTaskService(authenticator, agents, mock(SecretProvider.class),
                policy, PASS_THROUGH, audit, hops, upstream(), streamingConnector(), new A2aStreamingProperties());
        service.setOwnedCredentials(ownedCredentials());
        service.setPeerProtocols(peerProtocols());
        service.setClientCertificates(certificates);
        service.setRouter(router);
        return service;
    }

    private DefaultA2aStreamingService streamingService() {
        A2aLoopDetector loops = mock(A2aLoopDetector.class);
        when(loops.evaluate(any())).thenReturn(A2aLoopDetectionResult.NO_LOOP);
        DefaultA2aStreamingService service = new DefaultA2aStreamingService(authenticator, agents,
                mock(SecretProvider.class), policy, PASS_THROUGH, loops, mock(A2aSessionTracker.class), audit, hops,
                streamingConnector(), new A2aStreamingProperties());
        service.setOwnedCredentials(ownedCredentials());
        service.setPeerProtocols(peerProtocols());
        service.setClientCertificates(certificates);
        service.setRouter(router);
        return service;
    }

    private static Map<String, Object> messageParams() {
        Map<String, Object> part = new LinkedHashMap<>(Map.of("kind", "text", "text", "hello"));
        Map<String, Object> message = new LinkedHashMap<>(Map.of("role", "user", "messageId", "m1",
                "parts", new ArrayList<>(List.of(part))));
        return new LinkedHashMap<>(Map.of("message", message));
    }

    private A2aRequest request(String operation, Map<String, Object> params) {
        return A2aRequest.builder().workspaceId(WORKSPACE).principal("raw-key").targetAgentId("researcher")
                .operation(operation).params(params).sessionId("s1").traceId("tr1").build();
    }

    /** Runs one hop of the given kind and returns its hop row. */
    private A2aHopRecord hop(String operation) {
        org.mockito.Mockito.clearInvocations(hops, audit);
        switch (operation) {
            case "message/send" -> {
                A2aResponse response = sendChain().execute(request(operation, messageParams()));
                assertThat(response.getHttpStatus()).as("send: %s", response.getErrorMessage()).isEqualTo(200);
            }
            case "message/stream" -> streamingService().openStream(request(operation, messageParams()))
                    .forEachRemaining(e -> { });
            case "tasks/resubscribe" -> taskService().resubscribe(request(operation, Map.of("id", "task-1")))
                    .forEachRemaining(e -> { });
            default -> taskService().execute(request(operation, new LinkedHashMap<>(Map.of("id", "task-1"))));
        }
        ArgumentCaptor<A2aHopRecord> row = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops, atLeastOnce()).save(row.capture());
        return row.getValue();
    }

    /**
     * The {@code client_cert_sha256} of the hop's first event: {@code A2A_HOP_INTENT} for a send or a stream, the
     * operation's own event ({@code A2A_TASK_GET}, …) for a task call.
     */
    private String intentFingerprint() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        AuditEvent first = events.getAllValues().stream().filter(e -> e.payload().containsKey("auth_mode"))
                .findFirst().orElseThrow();
        return (String) first.payload().get(A2aClientCertificates.FINGERPRINT_FIELD);
    }

    private AuditEvent refusal() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(refusals, atLeastOnce()).write(events.capture());
        return events.getAllValues().stream().filter(e -> A2aClientCertificates.REFUSED_EVENT.equals(e.eventType()))
                .findFirst().orElseThrow();
    }

    /** The hop's first audit event: {@code A2A_HOP_INTENT} for a send or a stream, the operation's own for a task call. */
    private Map<String, Object> intent() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        return events.getAllValues().stream().filter(e -> e.payload().containsKey("auth_mode"))
                .findFirst().orElseThrow().payload();
    }

    @ParameterizedTest(name = "{0} to a {1} {2} runtime")
    @org.junit.jupiter.params.provider.CsvSource(textBlock = """
            message/send, 0.3, JSONRPC
            message/send, 1.0, HTTP+JSON
            message/stream, 0.3, JSONRPC
            message/stream, 1.0, HTTP+JSON
            tasks/get, 0.3, JSONRPC
            tasks/get, 1.0, HTTP+JSON
            tasks/resubscribe, 1.0, JSONRPC
            """)
    void everyHopPathToARuntimePresentsTheGatewaysEnrolmentCertificate(String operation, String version,
                                                                        String peerBinding) {
        peerVersion = version;
        binding = peerBinding;

        hop(operation);

        assertThat(seen).containsExactly("CN=gateway:default");
        assertThat(intent()).containsEntry(A2aClientCertificates.FINGERPRINT_FIELD, enrolled.get().sha256())
                .containsEntry(A2aClientCertificates.SOURCE_FIELD, A2aClientCertificates.SOURCE_GATEWAY);
        assertThat(String.valueOf(intent())).doesNotContain("PRIVATE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get"})
    void aRenewedCertificateIsPresentedOnTheNextHop(String operation) throws Exception {
        hop(operation);
        String before = (String) intent().get(A2aClientCertificates.FINGERPRINT_FIELD);
        enrolled.set(issued("gateway:default:renewed", controlPlaneCa));

        hop(operation);

        assertThat(seen).containsExactly("CN=gateway:default", "CN=gateway:default:renewed");
        assertThat(intent().get(A2aClientCertificates.FINGERPRINT_FIELD)).isNotEqualTo(before)
                .isEqualTo(enrolled.get().sha256());
    }

    @Test
    void anAgentNoRuntimeServesPresentsNoCertificate() {
        servedByRuntime = false;

        A2aResponse response = sendChain().execute(request("message/send", messageParams()));

        assertThat(response.getErrorCode()).as("the peer refuses the handshake").isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(seen).isEmpty();
    }

    @Test
    void aGatewayThatIsNotEnrolledPresentsNoCertificateAndIsNotRefusedByItself() {
        enrolled.set(null);

        A2aResponse response = sendChain().execute(request("message/send", messageParams()));

        assertThat(response.getErrorCode()).as("the runtime decides, not the gateway")
                .isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(seen).isEmpty();
        verify(refusals, org.mockito.Mockito.never()).write(any());
    }

    @Test
    void anExpiredEnrolmentCertificateIsNotPresented() throws Exception {
        TestPki.Issued leaf = TestPki.leaf("gateway:default", TestPki.ec(), controlPlaneCa, null,
                Instant.now().minus(Duration.ofDays(10)), Instant.now().minus(Duration.ofDays(1)));
        enrolled.set(ClientCertificate.parse(TestPki.pem(leaf.keys().getPrivate(), leaf.cert())));

        A2aResponse response = sendChain().execute(request("message/send", messageParams()));

        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(seen).isEmpty();
    }

    @Test
    void aCertificateFromAnotherCaIsRejectedByTheRuntime() throws Exception {
        enrolled.set(issued("gateway:default", otherCa));

        A2aResponse response = sendChain().execute(request("message/send", messageParams()));

        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(seen).isEmpty();
    }

    @Test
    void anAgentWithItsOwnCertificateKeepsPresentingIt() throws Exception {
        scheme = A2aAuthScheme.MUTUAL_TLS;
        TestPki.Issued leaf = TestPki.leaf("researcher-own", controlPlaneCa);
        owned.put(REF, TestPki.pem(leaf.keys().getPrivate(), leaf.cert()));

        hop("message/send");

        assertThat(seen).containsExactly("CN=researcher-own");
        assertThat(intent()).containsEntry(A2aClientCertificates.SOURCE_FIELD, A2aClientCertificates.SOURCE_AGENT)
                .containsEntry(A2aClientCertificates.FINGERPRINT_FIELD, ClientCertificate.parse(owned.get(REF)).sha256());
    }
}
