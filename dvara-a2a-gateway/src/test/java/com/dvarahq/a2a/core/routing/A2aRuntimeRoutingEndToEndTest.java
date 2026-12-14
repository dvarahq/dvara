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
package com.dvarahq.a2a.core.routing;

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.a2a.core.A2aPeerProtocols;
import com.dvarahq.a2a.core.A2aProtocolVersions;
import com.dvarahq.a2a.core.DefaultA2aGatewayService;
import com.dvarahq.a2a.core.filter.A2aAuditFilter;
import com.dvarahq.a2a.core.filter.A2aRegistryFilter;
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.streaming.DefaultA2aStreamingService;
import com.dvarahq.a2a.core.tasks.DefaultA2aTaskService;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.exception.GatewayException;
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
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.a2a.routing.A2aServingRuntime;
import com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeLookup;
import com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeStore;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tier 2 — the gateway sends A2A hops for an agent served by several agent runtimes to the runtime that
 * should take them, on every hop path (the send chain, streaming, task calls), against two real local runtimes that
 * answer a task they do not hold with A2A's {@code TaskNotFoundError}, as an agent runtime does. Each runtime's card names
 * its own address, so a card cached for one runtime and used for the other would refuse the hop.
 */
class A2aRuntimeRoutingEndToEndTest {

    private static final String WORKSPACE = "ws-routing";
    private static final String AGENT = "researcher";

    private static final PiiEnforcer PASS_THROUGH = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public String enforceBlob(String content, String workspaceId) { return content; }
    };

    /** One local agent runtime: the tasks it holds, and each call it got as "method task-id". */
    private static final class Runtime {
        final String name;
        final HttpServer server;
        final Set<String> holds = ConcurrentHashMap.newKeySet();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicInteger created = new AtomicInteger();

        Runtime(String name) throws Exception {
            this.name = name;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/a2a/" + AGENT, exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                @SuppressWarnings("unchecked")
                Map<String, Object> rpc = com.dvarahq.core.util.JsonMapper.instance().readValue(body, Map.class);
                String method = String.valueOf(rpc.get("method"));
                @SuppressWarnings("unchecked")
                Map<String, Object> params = rpc.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p
                        : Map.of();
                String taskId = params.get("id") instanceof String id ? id
                        : params.get("message") instanceof Map<?, ?> m && m.get("taskId") instanceof String id ? id
                        : null;
                calls.add(method + " " + taskId);
                boolean stream = method.equals("message/stream");
                String result;
                if (taskId == null) {
                    taskId = name + "-task-" + created.incrementAndGet();
                    holds.add(taskId);
                    result = task(taskId);
                } else if (holds.contains(taskId)) {
                    result = task(taskId);
                } else {
                    result = null;
                }
                String reply = result != null
                        ? "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + result + "}"
                        : "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"error\":{\"code\":-32001,\"message\":\"Task not found\"}}";
                byte[] bytes = (stream ? "data: " + reply + "\n\n" : reply).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
        }

        static String task(String id) {
            return "{\"id\":\"" + id + "\",\"contextId\":\"ctx-" + id + "\",\"kind\":\"task\","
                    + "\"status\":{\"state\":\"working\"}}";
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a/" + AGENT;
        }
    }

    private Runtime a;
    private Runtime b;
    private List<A2aServingRuntime> serving;

    /** What the control plane's run records say, by task id; and how often it was asked. */
    private final Map<String, String> controlPlane = new ConcurrentHashMap<>();
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final A2aTaskRuntimeLookup lookup = taskId -> {
        asked.add(taskId);
        String held = controlPlane.get(taskId);
        return held != null ? new A2aTaskRuntimeLookup.Held(held) : new A2aTaskRuntimeLookup.Unknown();
    };
    private final A2aTaskRuntimeStore store = A2aTaskRuntimeStore.inProcess(Duration.ofHours(1));
    private A2aRuntimeRouter router;

    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aCallerAuthenticator authenticator = mock(A2aCallerAuthenticator.class);
    private final A2aPolicyEngine policy = mock(A2aPolicyEngine.class);

    @BeforeEach
    void start() throws Exception {
        a = new Runtime("a");
        b = new Runtime("b");
        serving = List.of(new A2aServingRuntime("rt-a", a.url(), false), new A2aServingRuntime("rt-b", b.url(), false));
        when(agents.findByAgentIdAndWorkspaceId(AGENT, WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().agentId(AGENT).workspaceId(WORKSPACE)
                        .endpointUrl("http://127.0.0.1:9/stale-registry-endpoint")
                        .authScheme(A2aAuthScheme.HTTP).authMode(A2aAuthMode.STORED)
                        .servingRuntimes(serving).status(A2aAgentStatus.ACTIVE).build()));
        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId(WORKSPACE).name("ci-key").build());
        when(policy.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
        router = new A2aRuntimeRouter(store, lookup);
        A2aPeerProtocols protocols = peerProtocols();
        router.setOnCopy(copy -> copy.setPeerProtocol(protocols.choose(copy)));
        this.protocols = protocols;
    }

    private A2aPeerProtocols protocols;

    @AfterEach
    void stop() {
        a.server.stop(0);
        b.server.stop(0);
    }

    /** Each runtime's card offers one JSON-RPC interface, at the runtime's own address. */
    private static A2aPeerProtocols peerProtocols() {
        A2aPeerProtocols.CardSource cards = new A2aPeerProtocols.CardSource(x -> null,
                agent -> new A2aPeerProtocols.PeerCard(Map.of("supportedInterfaces", List.of(Map.of(
                        "url", agent.getEndpointUrl(), "protocolBinding", "JSONRPC", "protocolVersion", "0.3"))),
                        Instant.now()));
        return new A2aPeerProtocols(new A2aProtocolVersions(true), cards, 300);
    }

    private A2aUpstreamConnector upstream() {
        A2aUpstreamConnector connector = new A2aUpstreamConnector(
                RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                A2aEndpointTransport.plaintextAllowed());
        connector.setRouter(router);
        return connector;
    }

    private A2aStreamingConnector streamingConnector() {
        return new A2aStreamingConnector(new A2aStreamingProperties(), A2aEndpointTransport.plaintextAllowed(), null,
                RegisteredUpstreamEgress.loopbackAllowedForTests());
    }

    private DefaultA2aGatewayService sendChain() {
        A2aRegistryFilter registry = new A2aRegistryFilter(agents, mock(SecretProvider.class));
        registry.setPeerProtocols(protocols);
        registry.setDeferCredentials(true);
        registry.setRouter(router);
        return new DefaultA2aGatewayService(List.of(
                new A2aAuditFilter(mock(A2aAuditWriter.class), mock(A2aHopRepository.class)), registry,
                new com.dvarahq.a2a.core.filter.A2aCredentialFilter(registry), upstream()));
    }

    private DefaultA2aTaskService taskService() {
        DefaultA2aTaskService service = new DefaultA2aTaskService(authenticator, agents, mock(SecretProvider.class),
                policy, PASS_THROUGH, mock(A2aAuditWriter.class), mock(A2aHopRepository.class), upstream(),
                streamingConnector(), new A2aStreamingProperties());
        service.setPeerProtocols(protocols);
        service.setRouter(router);
        return service;
    }

    private DefaultA2aStreamingService streamingService() {
        A2aLoopDetector loops = mock(A2aLoopDetector.class);
        when(loops.evaluate(any())).thenReturn(A2aLoopDetectionResult.NO_LOOP);
        DefaultA2aStreamingService service = new DefaultA2aStreamingService(authenticator, agents,
                mock(SecretProvider.class), policy, PASS_THROUGH, loops, mock(A2aSessionTracker.class),
                mock(A2aAuditWriter.class), mock(A2aHopRepository.class), streamingConnector(),
                new A2aStreamingProperties());
        service.setPeerProtocols(protocols);
        service.setRouter(router);
        return service;
    }

    private static A2aRequest request(String operation, Map<String, Object> params) {
        return A2aRequest.builder().workspaceId(WORKSPACE).principal("raw-key").apiKeyId("k1")
                .targetAgentId(AGENT).operation(operation).params(params).sessionId("s1").traceId("tr1").build();
    }

    private static Map<String, Object> message(String taskId) {
        Map<String, Object> part = new LinkedHashMap<>(Map.of("kind", "text", "text", "hello"));
        Map<String, Object> message = new LinkedHashMap<>(Map.of("role", "user", "messageId", "m1",
                "parts", new ArrayList<>(List.of(part))));
        if (taskId != null) {
            message.put("taskId", taskId);
        }
        return new LinkedHashMap<>(Map.of("message", message));
    }

    private A2aResponse send(String taskId) {
        return sendChain().execute(request("message/send", message(taskId)));
    }

    private A2aResponse get(String taskId) {
        return taskService().execute(request("tasks/get", new LinkedHashMap<>(Map.of("id", taskId))));
    }

    private void drain(String runtimeId) {
        serving = serving.stream().map(r -> r.runtimeId().equals(runtimeId)
                ? new A2aServingRuntime(r.runtimeId(), r.url(), true) : r).toList();
    }

    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void aNewTaskGoesToARuntimeThatIsNotDraining_andItsFollowUpsToThatRuntime_withoutAskingControlPlane() {
        drain("rt-a");
        for (int i = 0; i < 4; i++) {
            A2aResponse created = send(null);
            assertThat(created.getHttpStatus()).isEqualTo(200);
        }
        assertThat(a.calls).isEmpty();
        assertThat(b.calls).hasSize(4);

        A2aResponse read = get("b-task-1");
        assertThat(read.getHttpStatus()).isEqualTo(200);
        A2aResponse continued = send("b-task-2");
        assertThat(continued.getHttpStatus()).isEqualTo(200);
        assertThat(b.calls).contains("tasks/get b-task-1", "message/send b-task-2");
        assertThat(a.calls).isEmpty();
        assertThat(asked).isEmpty();
    }

    @Test
    void aFollowUpThisGatewayDoesNotKnowIsSentWhereControlPlaneSays_andRemembered() {
        b.holds.add("t-1");
        controlPlane.put("t-1", "rt-b");

        assertThat(get("t-1").getHttpStatus()).isEqualTo(200);
        assertThat(get("t-1").getHttpStatus()).isEqualTo(200);

        assertThat(b.calls).containsExactly("tasks/get t-1", "tasks/get t-1");
        assertThat(a.calls).isEmpty();
        assertThat(asked).containsExactly("t-1");
    }

    @Test
    void aRuntimeThatDoesNotHoldTheTask_makesTheGatewayAskControlPlaneOnce_andSendOnceMoreToTheRuntimeItNames() {
        store.remember(WORKSPACE, AGENT, "t-2", "rt-a");   // what this gateway remembered, out of date
        b.holds.add("t-2");
        controlPlane.put("t-2", "rt-b");

        A2aResponse read = get("t-2");

        assertThat(read.getHttpStatus()).isEqualTo(200);
        assertThat(a.calls).containsExactly("tasks/get t-2");
        assertThat(b.calls).containsExactly("tasks/get t-2");
        assertThat(asked).containsExactly("t-2");
        assertThat(store.find(WORKSPACE, AGENT, "t-2")).contains("rt-b");
    }

    @Test
    void whenControlPlaneNamesTheSameRuntime_theRuntimesAnswerStands_andNothingIsSentAgain() {
        store.remember(WORKSPACE, AGENT, "t-3", "rt-a");
        controlPlane.put("t-3", "rt-a");

        A2aResponse read = get("t-3");

        assertThat(read.getHttpStatus()).isNotEqualTo(200);
        assertThat(read.getUpstreamError()).containsEntry("code", -32001);
        assertThat(a.calls).containsExactly("tasks/get t-3");
        assertThat(b.calls).isEmpty();
    }

    @Test
    void aFollowUpForARuntimeThatNoLongerServesTheAgentIsRefused_namingIt_andSentNowhere() {
        controlPlane.put("t-4", "rt-gone");

        A2aResponse sent = send("t-4");
        assertThat(sent.getErrorCode()).isEqualTo(A2aRuntimeRouter.RUNTIME_GONE_CODE);
        assertThat(sent.getHttpStatus()).isEqualTo(409);
        assertThat(sent.getErrorMessage()).contains("rt-gone");

        assertThatThrownBy(() -> get("t-4"))
                .isInstanceOf(GatewayException.class)
                .hasFieldOrPropertyWithValue("code", A2aRuntimeRouter.RUNTIME_GONE_CODE)
                .hasMessageContaining("rt-gone");

        assertThat(a.calls).isEmpty();
        assertThat(b.calls).isEmpty();
    }

    @Test
    void aTaskControlPlaneDoesNotKnowIsRefused_andWhenEveryRuntimeDrainsNoNewTaskIsSent() {
        assertThat(send("t-unknown").getErrorCode()).isEqualTo(A2aRuntimeRouter.TASK_NOT_FOUND_CODE);
        drain("rt-a");
        drain("rt-b");
        A2aResponse refused = send(null);
        assertThat(refused.getErrorCode()).isEqualTo(A2aRuntimeRouter.NO_RUNTIME_CODE);
        assertThat(refused.getHttpStatus()).isEqualTo(503);
        assertThat(a.calls).isEmpty();
        assertThat(b.calls).isEmpty();
    }

    @Test
    void aDrainingRuntimeStillAnswersTheFollowUpsOfTheTasksItHolds() {
        a.holds.add("t-5");
        controlPlane.put("t-5", "rt-a");
        drain("rt-a");

        assertThat(get("t-5").getHttpStatus()).isEqualTo(200);
        assertThat(a.calls).containsExactly("tasks/get t-5");
    }

    @Test
    void aStreamedNewTaskIsRememberedWithItsRuntime_soItsFollowUpGoesThereWithoutAskingControlPlane() {
        drain("rt-b");
        streamingService().openStream(request("message/stream", message(null))).forEachRemaining(e -> { });
        assertThat(a.calls).containsExactly("message/stream null");

        assertThat(get("a-task-1").getHttpStatus()).isEqualTo(200);
        assertThat(a.calls).contains("tasks/get a-task-1");
        assertThat(asked).isEmpty();
    }

    @Test
    void anAgentThatListsNoRuntimesIsCalledAtItsEndpointAsBefore() {
        when(agents.findByAgentIdAndWorkspaceId(AGENT, WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().agentId(AGENT).workspaceId(WORKSPACE).endpointUrl(a.url())
                        .authScheme(A2aAuthScheme.HTTP).authMode(A2aAuthMode.STORED)
                        .status(A2aAgentStatus.ACTIVE).build()));

        assertThat(send(null).getHttpStatus()).isEqualTo(200);
        assertThat(get("a-task-1").getHttpStatus()).isEqualTo(200);
        assertThat(a.calls).containsExactly("message/send null", "tasks/get a-task-1");
        assertThat(asked).isEmpty();
    }

    @Test
    void tasksListIsRefusedForAnAgentServedByRuntimes() {
        assertThatThrownBy(() -> taskService().execute(request("tasks/list", new LinkedHashMap<>())))
                .isInstanceOf(GatewayException.class)
                .hasFieldOrPropertyWithValue("code", A2aRuntimeRouter.LIST_NOT_ROUTED_CODE);
    }
}
