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
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.streaming.DefaultA2aStreamingService;
import com.dvarahq.a2a.core.tasks.DefaultA2aTaskService;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.credential.CredentialFingerprint;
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
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Each A2A hop path records, on its hop row, the fingerprint of the stored credential it actually sent to the
 * peer, and never the credential. The fingerprint is wired into the send path ({@code A2aAuditFilter}), the task
 * operations ({@code DefaultA2aTaskService}, including {@code tasks/resubscribe}) and streaming
 * ({@code DefaultA2aStreamingService}); only the send path had a test of its own. Here every path runs end to end
 * against a real local peer, at A2A 0.3 and 1.0, and the test compares
 * the fingerprint on the hop row with the credential the peer received, before and after a credential rotation.
 */
class A2aHopCredentialFingerprintTest {

    private static final String WORKSPACE = "t1";
    private static final String REF = "researcher-key";
    private static final String FIRST = "peer-secret-first-0123456789";
    private static final String ROTATED = "peer-secret-rotated-9876543210";

    private static final PiiEnforcer PASS_THROUGH = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public String enforceBlob(String content, String workspaceId) { return content; }
    };

    private HttpServer peer;
    /** The credential the peer received on each request, in order: the X-API-Key header, or "-" when none came. */
    private final List<String> received = new CopyOnWriteArrayList<>();
    /** The workspace's credential store: rotating a credential replaces the secret under the same reference. */
    private final Map<String, String> owned = new ConcurrentHashMap<>();

    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aHopRepository hops = mock(A2aHopRepository.class);
    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final A2aCallerAuthenticator authenticator = mock(A2aCallerAuthenticator.class);
    private final A2aPolicyEngine policy = mock(A2aPolicyEngine.class);

    private A2aAuthMode authMode = A2aAuthMode.STORED;
    private String credentialRef = REF;
    private String peerVersion = "0.3";

    @BeforeEach
    void startPeer() throws Exception {
        owned.put(REF, FIRST);
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/a2a", exchange -> {
            String key = exchange.getRequestHeaders().getFirst("X-API-Key");
            String bearer = exchange.getRequestHeaders().getFirst("Authorization");
            received.add(key != null ? key : bearer != null ? bearer : "-");
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean v1 = "1.0".equals(peerVersion);
            boolean stream = body.contains("\"method\":\"message/stream\"")
                    || body.contains("\"method\":\"tasks/resubscribe\"")
                    || body.contains("\"method\":\"SendStreamingMessage\"")
                    || body.contains("\"method\":\"SubscribeToTask\"");
            String message = v1
                    ? "{\"message\":{\"messageId\":\"r1\",\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"ok\"}]}}"
                    : "{\"kind\":\"message\",\"messageId\":\"r1\",\"role\":\"agent\",\"parts\":[{\"kind\":\"text\",\"text\":\"ok\"}]}";
            String task = v1
                    ? "{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}"
                    : "{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"kind\":\"task\",\"status\":{\"state\":\"completed\"}}";
            boolean send = body.contains("\"method\":\"message/") || body.contains("\"method\":\"SendMessage\"")
                    || body.contains("\"method\":\"SendStreamingMessage\"");
            String result = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + (send ? message : task) + "}";
            byte[] reply;
            if (stream) {
                reply = ("data: " + result + "\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            } else {
                reply = result.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        peer.start();

        when(agents.findByAgentIdAndWorkspaceId("researcher", WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().agentId("researcher").workspaceId(WORKSPACE)
                        .endpointUrl(endpoint()).authScheme(A2aAuthScheme.API_KEY).authMode(authMode)
                        .delegatedPassthrough(authMode == A2aAuthMode.DELEGATED)   // An explicit choice
                        .credentialRef(credentialRef).status(A2aAgentStatus.ACTIVE).build()));
        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId(WORKSPACE).name("ci-key").build());
        when(policy.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
    }

    @AfterEach
    void stopPeer() {
        peer.stop(0);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + peer.getAddress().getPort() + "/a2a";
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

    /** The peer's card offers one interface, at {@link #peerVersion}, so that is the version each hop uses. */
    private A2aPeerProtocols peerProtocols() {
        A2aPeerProtocols.CardSource cards = new A2aPeerProtocols.CardSource(a -> null, a -> new A2aPeerProtocols.PeerCard(
                Map.of("supportedInterfaces", List.of(Map.of("url", endpoint(), "protocolBinding", "JSONRPC",
                        "protocolVersion", peerVersion))), Instant.now()));
        return new A2aPeerProtocols(new A2aProtocolVersions(true), cards, 1);
    }

    private A2aUpstreamConnector upstream() {
        return new A2aUpstreamConnector(RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                A2aEndpointTransport.plaintextAllowed());
    }

    private A2aStreamingConnector streamingConnector() {
        return new A2aStreamingConnector(new A2aStreamingProperties(), A2aEndpointTransport.plaintextAllowed(), null,
                RegisteredUpstreamEgress.loopbackAllowedForTests());
    }

    private DefaultA2aGatewayService sendChain() {
        A2aRegistryFilter registry = new A2aRegistryFilter(agents, mock(SecretProvider.class));
        registry.setOwnedCredentials(ownedCredentials());
        registry.setPeerProtocols(peerProtocols());
        return new DefaultA2aGatewayService(List.of(new A2aAuditFilter(audit, hops), registry, upstream()));
    }

    private DefaultA2aTaskService taskService() {
        DefaultA2aTaskService service = new DefaultA2aTaskService(authenticator, agents, mock(SecretProvider.class),
                policy, PASS_THROUGH, audit, hops, upstream(), streamingConnector(), new A2aStreamingProperties());
        service.setOwnedCredentials(ownedCredentials());
        service.setPeerProtocols(peerProtocols());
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
        return service;
    }

    // ---- one hop of each kind ----

    private static Map<String, Object> messageParams() {
        Map<String, Object> part = new LinkedHashMap<>(Map.of("kind", "text", "text", "hello"));
        Map<String, Object> message = new LinkedHashMap<>(Map.of("role", "user", "messageId", "m1",
                "parts", new ArrayList<>(List.of(part))));
        return new LinkedHashMap<>(Map.of("message", message));
    }

    private static Map<String, Object> taskParams(String operation) {
        Map<String, Object> params = new LinkedHashMap<>(Map.of("id", "task-1"));
        if (operation.startsWith("tasks/pushNotificationConfig/") && !operation.endsWith("/list")) {
            params.put("pushNotificationConfigId", "cfg-1");
        }
        return params;
    }

    private A2aRequest request(String operation, Map<String, Object> params) {
        return A2aRequest.builder().workspaceId(WORKSPACE).principal("raw-key").targetAgentId("researcher")
                .operation(operation).params(params).sessionId("s1").traceId("tr1")
                .delegatedToken("caller-own-token-abcdefghijkl").build();
    }

    /** Runs one hop of the given kind and returns its hop row. */
    private A2aHopRecord hop(String operation) {
        org.mockito.Mockito.clearInvocations(hops);
        switch (operation) {
            case "message/send" -> sendChain().execute(request(operation, messageParams()));
            case "message/stream" -> streamingService().openStream(request(operation, messageParams()))
                    .forEachRemaining(e -> { });
            case "tasks/resubscribe" -> taskService().resubscribe(request(operation, taskParams(operation)))
                    .forEachRemaining(e -> { });
            default -> taskService().execute(request(operation, taskParams(operation)));
        }
        ArgumentCaptor<A2aHopRecord> row = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops, atLeastOnce()).save(row.capture());
        assertThat(row.getAllValues()).as("one hop row for %s", operation).hasSize(1);
        assertThat(row.getValue().getOperation()).isEqualTo(operation);
        return row.getValue();
    }

    private static final String HOP_KINDS = """
            message/send, 0.3
            message/send, 1.0
            message/stream, 0.3
            message/stream, 1.0
            tasks/get, 0.3
            tasks/get, 1.0
            tasks/cancel, 0.3
            tasks/cancel, 1.0
            tasks/resubscribe, 0.3
            tasks/resubscribe, 1.0
            tasks/pushNotificationConfig/get, 0.3
            tasks/pushNotificationConfig/get, 1.0
            tasks/pushNotificationConfig/list, 0.3
            tasks/pushNotificationConfig/list, 1.0
            tasks/pushNotificationConfig/delete, 0.3
            tasks/pushNotificationConfig/delete, 1.0
            """;

    @ParameterizedTest(name = "{0} to a {1} peer")
    @CsvSource(textBlock = HOP_KINDS)
    void theHopRecordsTheFingerprintOfTheCredentialThePeerReceived(String operation, String version) {
        peerVersion = version;

        A2aHopRecord row = hop(operation);

        assertThat(received).as("the peer received the stored credential").containsExactly(FIRST);
        assertThat(row.getPeerA2aVersion()).as("the hop went to the peer at %s", version).isEqualTo(version);
        assertThat(row.getAuthMode()).isEqualTo("STORED");
        assertThat(row.getCredentialFingerprint())
                .isEqualTo(CredentialFingerprint.of(received.getFirst()))
                .hasSize(24)
                .doesNotContain(FIRST);
    }

    /**
     * Style evidence for A2A: after the credential under the same reference is rotated, the next hop sends the
     * new secret and its row carries the new fingerprint, so a search by the old fingerprint finds only the hops sent
     * before the rotation.
     */
    @ParameterizedTest(name = "{0} to a {1} peer")
    @CsvSource(textBlock = HOP_KINDS)
    void afterARotationTheNextHopRecordsTheNewCredentialsFingerprint(String operation, String version) {
        peerVersion = version;
        A2aHopRecord before = hop(operation);

        owned.put(REF, ROTATED);
        A2aHopRecord after = hop(operation);

        assertThat(received).containsExactly(FIRST, ROTATED);
        assertThat(before.getCredentialFingerprint()).isEqualTo(CredentialFingerprint.of(FIRST));
        assertThat(after.getCredentialFingerprint())
                .isEqualTo(CredentialFingerprint.of(ROTATED))
                .isNotEqualTo(before.getCredentialFingerprint())
                .doesNotContain(ROTATED);
    }

    /** A1 — a hop that sends no credential says so: the peer gets none and the row has no fingerprint. */
    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get", "tasks/resubscribe",
            "tasks/pushNotificationConfig/list"})
    void aHopThatSendsNoCredentialHasNoFingerprint(String operation) {
        credentialRef = null;

        A2aHopRecord row = hop(operation);

        assertThat(received).containsExactly("-");
        assertThat(row.getAuthScheme()).isEqualTo("NONE");
        assertThat(row.getCredentialFingerprint()).isNull();
    }

    /** A delegated hop forwards the caller's own token, which is not a stored credential and is never indexed as one. */
    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get", "tasks/resubscribe"})
    void aDelegatedHopHasNoFingerprint(String operation) {
        authMode = A2aAuthMode.DELEGATED;

        A2aHopRecord row = hop(operation);

        assertThat(received).containsExactly("Bearer caller-own-token-abcdefghijkl");
        assertThat(row.getAuthMode()).isEqualTo("DELEGATED");
        assertThat(row.getCredentialFingerprint()).isNull();
    }

    /** The credential reference names nothing the workspace owns: nothing is sent and nothing is fingerprinted. */
    @Test
    void aReferenceTheWorkspaceDoesNotOwnSendsAndRecordsNothing() {
        owned.clear();

        A2aHopRecord row = hop("tasks/get");

        assertThat(received).containsExactly("-");
        assertThat(row.getCredentialFingerprint()).isNull();
    }
}
