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
package com.dvarahq.a2a.core.runtime;

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.a2a.core.A2aDiscoveryProperties;
import com.dvarahq.a2a.core.DefaultA2aDiscoveryService;
import com.dvarahq.a2a.core.DefaultA2aGatewayService;
import com.dvarahq.a2a.core.filter.A2aAuditFilter;
import com.dvarahq.a2a.core.filter.A2aPiiFilter;
import com.dvarahq.a2a.core.filter.A2aPolicyFilter;
import com.dvarahq.a2a.core.filter.A2aRegistryFilter;
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.streaming.DefaultA2aStreamingService;
import com.dvarahq.a2a.core.tasks.DefaultA2aTaskService;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.core.util.JsonMapper;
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
import com.dvarahq.gateway.core.a2a.runtime.A2aAgentRuntime;
import com.dvarahq.gateway.core.a2a.runtime.A2aRuntimeType;
import com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.fasterxml.jackson.core.type.TypeReference;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An agent on LangGraph Platform, fronted by the A2A plane, end to end: a caller speaks A2A, the gateway runs
 * the governance chain (audit, registry, policy, PII) and calls the runtime's own runs API, here a local stub that
 * answers the way LangGraph does. Never a real cloud.
 */
class A2aLangGraphRuntimeEndToEndTest {

    private static final String WORKSPACE = "t1";
    private static final String REF = "langgraph-key";
    private static final String KEY = "lsv2_pt_test_key";
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    /** One request the stub runtime received. */
    record Received(String method, String path, Map<String, List<String>> headers, Map<String, Object> body) {
        String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().getFirst()).findFirst().orElse(null);
        }
    }

    private HttpServer runtime;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private int status = 200;
    private String answer = """
            {"messages":[{"type":"human","content":"hello"},{"type":"ai","content":"Hi from LangGraph"}]}""";

    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aHopRepository hops = mock(A2aHopRepository.class);
    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final A2aPolicyEngine policy = mock(A2aPolicyEngine.class);
    private final A2aCallerAuthenticator authenticator = mock(A2aCallerAuthenticator.class);

    private A2aAgentRuntime setting = A2aAgentRuntime.builder().type(A2aRuntimeType.LANGGRAPH).target("support-agent")
            .description("Answers support questions").build();
    private A2aRuntimes runtimes = A2aRuntimes.standard(true);

    /** Redacts one card number both ways, as a workspace's REDACT action does. */
    private final PiiEnforcer redactCardNumber = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public String enforceBlob(String content, String workspaceId) {
            return content.replace("4111-1111-1111-1111", "[REDACTED]");
        }
        @Override public String enforceResponseBlob(String content, String workspaceId) {
            return enforceBlob(content, workspaceId);
        }
    };

    @BeforeEach
    void startRuntime() throws Exception {
        runtime = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        runtime.createContext("/", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    Map.copyOf(exchange.getRequestHeaders()),
                    raw.isBlank() ? Map.of() : JsonMapper.instance().readValue(raw, MAP)));
            byte[] reply = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        runtime.start();

        when(agents.findByAgentIdAndWorkspaceId("support", WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().id("row-1").agentId("support").workspaceId(WORKSPACE)
                        .endpointUrl("http://127.0.0.1:" + runtime.getAddress().getPort())
                        .authScheme(A2aAuthScheme.API_KEY).authMode(A2aAuthMode.STORED).credentialRef(REF)
                        .runtime(setting).status(A2aAgentStatus.ACTIVE).build()));
        when(policy.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId(WORKSPACE).name("ci-key").build());
    }

    @AfterEach
    void stopRuntime() {
        runtime.stop(0);
    }

    // ---- message/send ----

    @Test
    void aSendIsARunOnTheRuntimeAndItsAnswerAnA2aMessage() {
        A2aResponse response = chain().execute(request(message("hello", "ctx-7")));

        assertThat(response.getHttpStatus()).as(response.getErrorMessage()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("kind", "message").containsEntry("role", "agent")
                .containsEntry("contextId", "ctx-7");
        assertThat(response.getBody().get("parts"))
                .isEqualTo(List.of(Map.of("kind", "text", "text", "Hi from LangGraph")));

        assertThat(received).hasSize(1);
        Received run = received.getFirst();
        assertThat(run.method()).isEqualTo("POST");
        assertThat(run.path()).isEqualTo("/runs/wait");
        assertThat(run.header("X-API-Key")).as("the key LangGraph reads").isEqualTo(KEY);
        assertThat(run.header("Content-Type")).startsWith("application/json");
        assertThat(run.header("X-Trace-Id")).isEqualTo("tr1");
        assertThat(run.body()).containsEntry("assistant_id", "support-agent")
                .containsEntry("input", Map.of("messages", List.of(Map.of("role", "user", "content", "hello"))))
                .containsEntry("metadata", Map.of("a2a_message_id", "m1", "a2a_context_id", "ctx-7"));
    }

    @Test
    void theRuntimeGetsNoA2aHeaders() {
        chain().execute(request(message("hello", null)));

        Received run = received.getFirst();
        assertThat(run.header("A2A-Version")).isNull();
        assertThat(run.header("A2A-Extensions")).isNull();
        assertThat(run.header("DvaraDeleg")).isNull();
    }

    @Test
    void aCallerAtA2aOnePointZeroIsServedTheSameAnswer() {
        A2aRequest request = request(message("hello", null));
        request.setProtocolVersion("1.0");

        A2aResponse response = chain().execute(request);

        assertThat(response.getHttpStatus()).as(response.getErrorMessage()).isEqualTo(200);
        assertThat(received).hasSize(1);
    }

    @Test
    void theHopIsAuditedAndRecordedWithItsRuntime() {
        chain().execute(request(message("hello", null)));

        ArgumentCaptor<A2aHopRecord> row = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops, atLeastOnce()).save(row.capture());
        assertThat(row.getValue().getHttpStatus()).isEqualTo(200);
        assertThat(row.getValue().getPeerA2aVersion()).as("the runtime is not called over A2A").isNull();
        assertThat(events("A2A_HOP_RESULT")).isNotEmpty()
                .allSatisfy(e -> assertThat(e.payload()).containsEntry("agent_runtime", "LANGGRAPH")
                        .doesNotContainKey("peer_a2a_version"));
    }

    // ---- governance: the same chain as an A2A peer ----

    @Test
    void aPolicyDenialSendsNothingToTheRuntime() {
        when(policy.evaluate(any())).thenReturn(A2aPolicyDecision.deny("no support agents"));

        A2aResponse response = chain().execute(request(message("hello", null)));

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_POLICY_DENIED");
        assertThat(received).isEmpty();
    }

    @Test
    void piiIsRedactedBothWays() {
        answer = """
                {"messages":[{"type":"ai","content":"Your card 4111-1111-1111-1111 is on file"}]}""";

        A2aResponse response = chain().execute(request(message("charge 4111-1111-1111-1111", null)));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(received.getFirst().body().get("input").toString()).contains("[REDACTED]")
                .doesNotContain("4111");
        assertThat(response.getBody().get("parts").toString()).contains("[REDACTED]").doesNotContain("4111");
    }

    // ---- off by default, and refused settings ----

    @Test
    void runtimesAreOffByDefaultAndNothingIsSent() {
        runtimes = A2aRuntimes.disabled();

        A2aResponse response = chain().execute(request(message("hello", null)));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(A2aRuntimes.DISABLED_CODE);
        assertThat(response.getErrorMessage()).contains("a2a.runtimes.enabled");
        assertThat(received).isEmpty();
    }

    @Test
    void aConnectorWithNoRuntimesWiredRefusesToo() {
        A2aUpstreamConnector bare = new A2aUpstreamConnector(
                RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                A2aEndpointTransport.plaintextAllowed());

        A2aResponse response = new DefaultA2aGatewayService(List.of(registry(), bare))
                .execute(request(message("hello", null)));

        assertThat(response.getErrorCode()).isEqualTo(A2aRuntimes.DISABLED_CODE);
        assertThat(received).isEmpty();
    }

    @Test
    void aRuntimeAgentWithNoTargetIsRefused() {
        setting = setting.toBuilder().target(" ").build();

        A2aResponse response = chain().execute(request(message("hello", null)));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(A2aRuntimes.CONFIG_INVALID_CODE);
        assertThat(response.getErrorMessage()).contains("runtime.target");
        assertThat(received).isEmpty();
    }

    @Test
    void aFilePartIsRefusedBeforeTheHopCounts() {
        Map<String, Object> params = message("hello", null);
        @SuppressWarnings("unchecked")
        List<Object> parts = (List<Object>) ((Map<String, Object>) params.get("message")).get("parts");
        parts.add(new LinkedHashMap<>(Map.of("kind", "file", "file",
                Map.of("uri", "https://files.example/a.pdf", "mimeType", "application/pdf"))));

        A2aResponse response = chain().execute(request(params));

        assertThat(response.getHttpStatus()).isEqualTo(400);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UNTRANSLATABLE");
        assertThat(response.getErrorMessage()).contains("LANGGRAPH").contains("text parts only");
        assertThat(received).isEmpty();
    }

    // ---- the runtime's failures ----

    @Test
    void aFailedRunIsAnUpstreamErrorAndItsTextIsNotReturned() {
        answer = """
                {"__error__":{"error":"GraphRecursionError","message":"internal db at 10.0.0.5 refused"}}""";

        A2aResponse response = chain().execute(request(message("hello", null)));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
        assertThat(response.getErrorMessage()).contains("GraphRecursionError").doesNotContain("10.0.0.5");
    }

    @Test
    void aRuntimeErrorStatusIsPassedOnAsAnUpstreamError() {
        status = 404;
        answer = """
                {"detail":"Assistant not found"}""";

        A2aResponse response = chain().execute(request(message("hello", null)));

        assertThat(response.getHttpStatus()).isEqualTo(404);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
        assertThat(response.getUpstreamError()).isNull();
    }

    @Test
    void aStateWithNoAiMessageIsAnInvalidAnswer() {
        answer = """
                {"messages":[{"type":"human","content":"hello"}]}""";

        A2aResponse response = chain().execute(request(message("hello", null)));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_INVALID_RESPONSE");
    }

    @Test
    void aStateWithNoMessagesComesBackWholeAsData() {
        answer = """
                {"ticket":{"id":42,"priority":"high"}}""";

        A2aResponse response = chain().execute(request(message("open a ticket", null)));

        assertThat(response.getHttpStatus()).as(response.getErrorMessage()).isEqualTo(200);
        assertThat(response.getBody().get("parts")).isEqualTo(List.of(Map.of("kind", "data",
                "data", Map.of("ticket", Map.of("id", 42, "priority", "high")))));
    }

    // ---- what the first slice does not serve ----

    @ParameterizedTest
    @ValueSource(strings = {"message/stream", "tasks/get", "tasks/cancel"})
    void streamsAndTaskCallsAreRefusedAndNothingIsSent(String operation) {
        assertThatThrownBy(() -> {
            switch (operation) {
                case "message/stream" -> streamingService().openStream(requestFor(operation, message("hello", null)))
                        .forEachRemaining(e -> { });
                default -> taskService().execute(requestFor(operation, new LinkedHashMap<>(Map.of("id", "task-1"))));
            }
        }).isInstanceOf(GatewayException.class)
                .satisfies(e -> {
                    assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_UNSUPPORTED_OPERATION");
                    assertThat(e.getMessage()).contains("message/send only");
                });
        assertThat(received).isEmpty();
    }

    // ---- the Agent Card ----

    @Test
    void theAgentCardIsMadeByTheGatewayAndMarkedSo() {
        Map<String, Object> card = discovery().discoverCard("support", "raw", false);

        assertThat(card).containsEntry("name", "support").containsEntry("description", "Answers support questions")
                .containsEntry("x-dvara-synthesised", true).containsEntry("x-dvara-runtime", "LANGGRAPH")
                .containsEntry("x-dvara-card-kind", "SYNTHESISED")
                .containsEntry("x-dvara-signature-trust", "UNSIGNED");
        assertThat(card.get("capabilities")).isEqualTo(Map.of("streaming", false, "pushNotifications", false));
        assertThat(received).as("nothing is fetched from the runtime").isEmpty();
        assertThat(events("A2A_CARD_DISCOVERED")).singleElement()
                .satisfies(e -> assertThat(e.payload()).containsEntry("card_kind", "SYNTHESISED")
                        .containsEntry("agent_runtime", "LANGGRAPH"));
    }

    /** The hop-time card reads (protocol choice, extension check) never fetch a card from a runtime. */
    @Test
    void theHopTimeCardReadsFetchNothingFromTheRuntime() {
        A2aAgent agent = agents.findByAgentIdAndWorkspaceId("support", WORKSPACE).orElseThrow();
        DefaultA2aDiscoveryService discovery = discovery();

        assertThat(discovery.loadCard(agent)).isNull();
        assertThat(discovery.peekCard(agent)).isNull();
        assertThat(received).isEmpty();
    }

    @Test
    void noCardIsServedWhileRuntimesAreOff() {
        runtimes = A2aRuntimes.disabled();

        assertThatThrownBy(() -> discovery().discoverCard("support", "raw", false))
                .isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode()).isEqualTo(A2aRuntimes.DISABLED_CODE);
        assertThat(received).isEmpty();
    }

    // ---- the gateway, wired as in production but with the runtime on loopback ----

    private WorkspaceCredentialResolver ownedCredentials() {
        return new WorkspaceCredentialResolver() {
            @Override public Optional<String> resolveOwned(String workspaceId, String secretKey) {
                return WORKSPACE.equals(workspaceId) && REF.equals(secretKey) ? Optional.of(KEY) : Optional.empty();
            }
            @Override public boolean owns(String workspaceId, String secretKey) {
                return WORKSPACE.equals(workspaceId) && REF.equals(secretKey);
            }
        };
    }

    private A2aRegistryFilter registry() {
        A2aRegistryFilter registry = new A2aRegistryFilter(agents, mock(SecretProvider.class));
        registry.setOwnedCredentials(ownedCredentials());
        return registry;
    }

    private DefaultA2aGatewayService chain() {
        A2aUpstreamConnector upstream = new A2aUpstreamConnector(
                RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                A2aEndpointTransport.plaintextAllowed());
        upstream.setRuntimes(runtimes);
        return new DefaultA2aGatewayService(List.of(new A2aAuditFilter(audit, hops), registry(),
                new A2aPolicyFilter(policy), new A2aPiiFilter(redactCardNumber, audit), upstream));
    }

    private A2aStreamingConnector streamingConnector() {
        return new A2aStreamingConnector(new A2aStreamingProperties(), A2aEndpointTransport.plaintextAllowed(), null,
                RegisteredUpstreamEgress.loopbackAllowedForTests());
    }

    private DefaultA2aTaskService taskService() {
        A2aUpstreamConnector upstream = new A2aUpstreamConnector(
                RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                A2aEndpointTransport.plaintextAllowed());
        DefaultA2aTaskService service = new DefaultA2aTaskService(authenticator, agents, mock(SecretProvider.class),
                policy, redactCardNumber, audit, hops, upstream, streamingConnector(), new A2aStreamingProperties());
        service.setOwnedCredentials(ownedCredentials());
        return service;
    }

    private DefaultA2aStreamingService streamingService() {
        A2aLoopDetector loops = mock(A2aLoopDetector.class);
        when(loops.evaluate(any())).thenReturn(A2aLoopDetectionResult.NO_LOOP);
        DefaultA2aStreamingService service = new DefaultA2aStreamingService(authenticator, agents,
                mock(SecretProvider.class), policy, redactCardNumber, loops, mock(A2aSessionTracker.class), audit, hops,
                streamingConnector(), new A2aStreamingProperties());
        service.setOwnedCredentials(ownedCredentials());
        return service;
    }

    private DefaultA2aDiscoveryService discovery() {
        ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId(WORKSPACE).name("ci-key").status(ApiKeyStatus.ACTIVE).build()));
        DefaultA2aDiscoveryService discovery = new DefaultA2aDiscoveryService(new A2aCallerAuthenticator(apiKeys),
                agents, audit, RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                new A2aDiscoveryProperties());
        discovery.setTransport(A2aEndpointTransport.plaintextAllowed());
        discovery.setRuntimes(runtimes);
        return discovery;
    }

    private static Map<String, Object> message(String text, String contextId) {
        Map<String, Object> part = new LinkedHashMap<>(Map.of("kind", "text", "text", text));
        Map<String, Object> message = new LinkedHashMap<>(Map.of("role", "user", "messageId", "m1",
                "parts", new ArrayList<>(List.of(part))));
        if (contextId != null) {
            message.put("contextId", contextId);
        }
        return new LinkedHashMap<>(Map.of("message", message));
    }

    private A2aRequest request(Map<String, Object> params) {
        return requestFor("message/send", params);
    }

    private A2aRequest requestFor(String operation, Map<String, Object> params) {
        return A2aRequest.builder().workspaceId(WORKSPACE).principal("raw-key").targetAgentId("support")
                .operation(operation).params(params).sessionId("s1").traceId("tr1").build();
    }

    private List<AuditEvent> events(String type) {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        return events.getAllValues().stream().filter(e -> type.equals(e.eventType())).toList();
    }
}
