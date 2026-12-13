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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.McpGatewayProperties;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code subscriptions/listen} on {@code /mcp}, MCP 2026-07-28. Each test POSTs what a 2026-07-28 client sends
 * through {@link NativeMcpServlet}, {@link McpHeaderGate}, the real {@link DvaraNativeMcpHandler} and
 * {@link McpSubscriptions}, and reads the event stream that comes back.
 */
class NativeMcpSubscriptionsTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();
    private static final String V = "2026-07-28";

    private HttpServletStatelessServerTransport transport;
    private McpServerRepository servers;
    private AuditWriter audit;
    private SimpleMeterRegistry meters;
    private DvaraNativeMcpHandler handler;
    private McpGatewayProperties.Subscriptions properties;
    /** What the per-poll check of the caller answers: null while the caller may still read. */
    private final AtomicReference<String> callerRefusal = new AtomicReference<>();
    private NativeMcpServlet servlet;
    private McpGatewayService gateway;
    /**
     * What the stub upstream servers hold, by workspace. A list that is {@code null} is not offered; a resource
     * is read by its server's own URI.
     */
    private final Map<String, AtomicReference<List<Map<String, Object>>>> upstreamPrompts = new ConcurrentHashMap<>();
    private final Map<String, AtomicReference<List<Map<String, Object>>>> upstreamResources = new ConcurrentHashMap<>();
    private final Map<String, String> upstreamContents = new ConcurrentHashMap<>();
    /** Governed upstream reads, by operation. */
    private final Map<String, AtomicInteger> upstreamReads = new ConcurrentHashMap<>();
    /** When set, the next reads of this operation fail as an upstream outage does. */
    private final AtomicInteger failNext = new AtomicInteger();

    @BeforeEach
    void setUp() {
        transport = mock(HttpServletStatelessServerTransport.class);
        servers = mock(McpServerRepository.class);
        audit = mock(AuditWriter.class);
        meters = new SimpleMeterRegistry();
        when(servers.findByWorkspaceId("ws-1")).thenReturn(List.of(github(McpServerStatus.ACTIVE)));
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(any(), any())).thenReturn(GuardrailScanResult.EMPTY);
        gateway = mock(McpGatewayService.class);
        when(gateway.execute(any())).thenAnswer(call -> upstream(call.getArgument(0)));
        handler = new DvaraNativeMcpHandler(servers, gateway, guardrail, JSON,
                mock(VirtualMcpResolver.class), "9.9.9");
        properties = new McpGatewayProperties.Subscriptions();
        properties.setPollInterval(Duration.ofMillis(10));
        properties.setUpstreamPollInterval(Duration.ofMillis(10));
        properties.setMaxLifetime(Duration.ofMillis(300));
        servlet = servlet(true);
    }

    private NativeMcpServlet servlet(boolean subscriptions) {
        NativeMcpServlet pod = new NativeMcpServlet(transport, handler, JSON, 1024 * 1024);
        pod.setHeaderGate(new McpHeaderGate(servers, mock(VirtualMcpResolver.class), mock(AuditWriter.class),
                new SimpleMeterRegistry()));
        if (subscriptions) {
            pod.setSubscriptions(new McpSubscriptions(handler, JSON, properties,
                    (credential, workspace) -> callerRefusal.get(), audit, meters));
            handler.setToolsListChangedOffered(true);
        }
        return pod;
    }

    /**
     * The stub upstream, reached through the governed chain as the handler reaches it. A server answers only
     * for its own workspace; a list it does not hold is "not offered", a resource it does not hold is not found.
     */
    private McpResponse upstream(McpRequest request) {
        String operation = request.getOperation();
        upstreamReads.computeIfAbsent(operation, k -> new AtomicInteger()).incrementAndGet();
        if (failNext.get() > 0 && failNext.getAndDecrement() > 0) {
            return McpResponse.builder().httpStatus(502).errorCode("upstream_error").build();
        }
        String workspace = request.getWorkspaceId();
        return switch (operation) {
            case "prompts/list" -> list("prompts", upstreamPrompts.get(workspace));
            case "resources/list" -> list("resources", upstreamResources.get(workspace));
            case "resources/read" -> {
                String uri = String.valueOf(request.getBody().get("uri"));
                String text = "github".equals(request.getServerId()) && "ws-1".equals(workspace)
                        ? upstreamContents.get(uri) : null;
                yield text == null
                        ? McpResponse.builder().httpStatus(404).errorCode("mcp_resource_not_found").build()
                        : McpResponse.builder().httpStatus(200)
                                .body(Map.of("contents", List.of(Map.of("uri", uri, "text", text)))).build();
            }
            default -> notOffered();
        };
    }

    private static McpResponse list(String key, AtomicReference<List<Map<String, Object>>> held) {
        List<Map<String, Object>> entries = held != null ? held.get() : null;
        return entries == null ? notOffered() : McpResponse.builder().httpStatus(200).body(Map.of(key, entries)).build();
    }

    private static McpResponse notOffered() {
        return McpResponse.builder().httpStatus(501)
                .errorCode(com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector.CAPABILITY_NOT_OFFERED).build();
    }

    private static List<Map<String, Object>> prompts(String... names) {
        return java.util.Arrays.stream(names).<Map<String, Object>>map(n -> Map.of("name", n)).toList();
    }

    private static List<Map<String, Object>> resources(String... uris) {
        return java.util.Arrays.stream(uris).<Map<String, Object>>map(u -> Map.of("uri", u, "name", u)).toList();
    }

    private static McpServer github(McpServerStatus status) {
        return McpServer.builder().serverId("github").workspaceId("ws-1").status(status)
                .toolCatalog(List.of(McpToolDefinition.builder().name("search").description("Search code")
                        .inputSchema(Map.of("type", "object")).build()))
                .build();
    }

    private static Map<String, Object> meta(String version) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("io.modelcontextprotocol/protocolVersion", version);
        meta.put("io.modelcontextprotocol/clientInfo", Map.of("name", "claude-code", "version", "3.0"));
        meta.put("io.modelcontextprotocol/clientCapabilities", Map.of());
        return meta;
    }

    private static Map<String, Object> listenParams(Map<String, Object> notifications) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("_meta", meta(V));
        if (notifications != null) {
            params.put("notifications", notifications);
        }
        return params;
    }

    private MockHttpServletResponse post(NativeMcpServlet target, Object id, String method, Map<String, Object> params,
                                         String version, List<String> scopes) throws Exception {
        return post(target, id, method, params, version, scopes, "ws-1", "dvara_key");
    }

    private MockHttpServletResponse post(NativeMcpServlet target, Object id, String method, Map<String, Object> params,
                                         String version, List<String> scopes, String workspace, String key)
            throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        message.put("params", params);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.setContent(JSON.writeValueAsString(message).getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Accept", "application/json, text/event-stream");
        request.addHeader("MCP-Protocol-Version", version);
        request.addHeader("Mcp-Method", method);
        request.setAttribute(NativeMcpEndpointFilter.WORKSPACE_ATTR, workspace);
        request.setAttribute(NativeMcpEndpointFilter.RAW_KEY_ATTR, key);
        request.setAttribute(NativeMcpEndpointFilter.SCOPES_ATTR, scopes);
        MockHttpServletResponse response = new MockHttpServletResponse();
        target.service(request, response);
        return response;
    }

    private MockHttpServletResponse listen(Object id, Map<String, Object> notifications) throws Exception {
        return post(servlet, id, "subscriptions/listen", listenParams(notifications), V, List.of());
    }

    /** The JSON messages of an event stream, in order; keep-alive comments are not messages. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> messages(MockHttpServletResponse response) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String line : response.getContentAsString().split("\n")) {
            if (line.startsWith("data: ")) {
                out.add(JSON.readValue(line.substring("data: ".length()), Map.class));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> subscriptionMeta(Map<String, Object> message) {
        Map<String, Object> container = message.containsKey("params") ? map(message.get("params"))
                : map(message.get("result"));
        return map(container.get("_meta"));
    }

    private List<AuditEvent> audited(String type) {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        return events.getAllValues().stream().filter(e -> type.equals(e.eventType())).toList();
    }

    // ── The stream ───────────────────────────────────────────────────────────────────────────────

    @Test
    void theAcknowledgmentComesFirstAndLeavesOutWhatTheServersDoNotOffer() throws Exception {
        Map<String, Object> asked = new LinkedHashMap<>();
        asked.put("toolsListChanged", true);
        asked.put("promptsListChanged", true);
        asked.put("resourcesListChanged", true);
        asked.put("resourceSubscriptions", List.of("dvara-mcp://github/file:///a"));

        MockHttpServletResponse response = listen(7, asked);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/event-stream");
        assertThat(response.getHeader("X-Accel-Buffering")).isEqualTo("no");
        List<Map<String, Object>> messages = messages(response);
        Map<String, Object> ack = messages.get(0);
        assertThat(ack.get("method")).isEqualTo("notifications/subscriptions/acknowledged");
        assertThat(subscriptionMeta(ack)).containsEntry("io.modelcontextprotocol/subscriptionId", 7);
        // The workspace's one server offers no prompts and no resources, so those are left out, as the
        // specification says ("promptsListChanged when the server has no prompts ... is omitted").
        assertThat(map(ack.get("params")).get("notifications")).isEqualTo(Map.of("toolsListChanged", true));
        // Nothing changed, so the stream carried only keep-alives until it ended.
        assertThat(response.getContentAsString()).contains(":\n\n");
        assertThat(messages).hasSize(2);
    }

    /**
     * The Tasks extension: "If a client requests task status notifications but does not declare the
     * io.modelcontextprotocol/tasks extension capability, the server MUST return" -32021.
     */
    @Test
    void taskIdsFromAClientThatDidNotDeclareTasksAreRefusedWithMissingCapability() throws Exception {
        MockHttpServletResponse response = listen(7, Map.of("taskIds", List.of("dvt1.a")));

        assertThat(response.getStatus()).isEqualTo(400);
        Map<String, Object> error = map(JSON.readValue(response.getContentAsString(), Map.class).get("error"));
        assertThat(error.get("code")).isEqualTo(-32021);
        assertThat(map(error.get("data")).get("requiredCapabilities"))
                .isEqualTo(Map.of("extensions", Map.of("io.modelcontextprotocol/tasks", Map.of())));
    }

    /** A client that declares Tasks is answered as before: no task id is acknowledged, since none is relayed. */
    @Test
    void taskIdsFromAClientThatDeclaredTasksAreNotAcknowledged() throws Exception {
        Map<String, Object> params = listenParams(Map.of("toolsListChanged", true, "taskIds", List.of("dvt1.a")));
        Map<String, Object> meta = new LinkedHashMap<>(map(params.get("_meta")));
        meta.put("io.modelcontextprotocol/clientCapabilities",
                Map.of("extensions", Map.of("io.modelcontextprotocol/tasks", Map.of())));
        params.put("_meta", meta);

        MockHttpServletResponse response = post(servlet, 8, "subscriptions/listen", params, V, List.of());

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(map(messages(response).get(0).get("params")).get("notifications"))
                .isEqualTo(Map.of("toolsListChanged", true));
    }

    @Test
    void theServerEndsTheStreamWithACompletionResultForTheListenRequest() throws Exception {
        List<Map<String, Object>> messages = messages(listen("sub-1", Map.of("toolsListChanged", true)));

        Map<String, Object> last = messages.get(messages.size() - 1);
        assertThat(last.get("id")).isEqualTo("sub-1");
        assertThat(map(last.get("result"))).containsEntry("resultType", "complete");
        assertThat(subscriptionMeta(last)).containsEntry("io.modelcontextprotocol/subscriptionId", "sub-1")
                .containsKey("io.modelcontextprotocol/serverInfo");
        AuditEvent closed = audited(McpSubscriptions.CLOSED_EVENT).get(0);
        assertThat(closed.payload()).containsEntry("reason", "max_lifetime").containsEntry("notifications_sent", 0)
                .containsEntry("subscription_id", "sub-1");
    }

    @Test
    void aQuarantinedServerChangesTheCallersToolListAndIsNotifiedOnce() throws Exception {
        // The first read is the list at opening, the second the first poll; from the third the server is quarantined,
        // so its tool leaves the list tools/list gives this caller.
        when(servers.findByWorkspaceId("ws-1")).thenReturn(List.of(github(McpServerStatus.ACTIVE)),
                List.of(github(McpServerStatus.ACTIVE)), List.of(github(McpServerStatus.QUARANTINED)));

        List<Map<String, Object>> messages = messages(listen(3, Map.of("toolsListChanged", true)));

        List<Map<String, Object>> changes = messages.stream()
                .filter(m -> "notifications/tools/list_changed".equals(m.get("method"))).toList();
        assertThat(changes).hasSize(1);
        assertThat(subscriptionMeta(changes.get(0))).containsEntry("io.modelcontextprotocol/subscriptionId", 3);
        // After the acknowledgment, never before it.
        assertThat(messages.get(0).get("method")).isEqualTo("notifications/subscriptions/acknowledged");
        assertThat(audited(McpSubscriptions.CLOSED_EVENT).get(0).payload()).containsEntry("notifications_sent", 1);
        assertThat(meters.counter("mcp_subscription_notifications_total", "type", "tools_list_changed").count())
                .isEqualTo(1.0);
    }

    @Test
    void aNotificationTheClientDidNotAskForIsNeverSent() throws Exception {
        upstreamPrompts.put("ws-1", new AtomicReference<>(prompts("review")));
        when(servers.findByWorkspaceId("ws-1")).thenReturn(List.of(github(McpServerStatus.ACTIVE)),
                List.of(github(McpServerStatus.ACTIVE)));

        List<Map<String, Object>> messages = messages(listen(4, Map.of("promptsListChanged", true)));

        assertThat(map(messages.get(0).get("params")).get("notifications"))
                .isEqualTo(Map.of("promptsListChanged", true));
        assertThat(messages).noneMatch(m -> "notifications/tools/list_changed".equals(m.get("method")));
        assertThat(messages).hasSize(2);
    }

    @Test
    void theOpeningIsAuditedWithWhatWasAskedAndWhatIsHonoured() throws Exception {
        listen(5, Map.of("toolsListChanged", true, "resourceSubscriptions", List.of("dvara-mcp://github/x")));

        AuditEvent opened = audited(McpSubscriptions.OPENED_EVENT).get(0);
        assertThat(opened.workspaceId()).isEqualTo("ws-1");
        assertThat(opened.payload()).containsEntry("surface", "native").containsEntry("subscription_id", "5")
                .containsEntry("honoured", List.of("toolsListChanged"))
                .containsEntry("mcp_protocol_version", V);
        assertThat(opened.payload().get("requested")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.list(String.class))
                .containsExactly("toolsListChanged", "resourceSubscriptions");
        // The URIs a client subscribes to are not recorded, only that it asked.
        assertThat(opened.payload().toString()).doesNotContain("dvara-mcp://github/x");
    }

    // ── Upstream prompt-list, resource-list and resource changes ─────────────────────────

    /** Runs {@code change} after {@code millis}, while a stream is open on the test thread. */
    private static void later(long millis, Runnable change) {
        CompletableFuture.runAsync(change, CompletableFuture.delayedExecutor(millis, TimeUnit.MILLISECONDS));
    }

    /** The notifications after the acknowledgment. */
    private static List<Map<String, Object>> changes(List<Map<String, Object>> messages) {
        return messages.stream().skip(1).filter(m -> m.get("method") != null).toList();
    }

    private static Object acknowledged(List<Map<String, Object>> messages) {
        return map(messages.get(0).get("params")).get("notifications");
    }

    @Test
    void aPromptListChangedUpstreamIsNotifiedOnce() throws Exception {
        properties.setMaxLifetime(Duration.ofMillis(600));
        upstreamPrompts.put("ws-1", new AtomicReference<>(prompts("review")));
        later(150, () -> upstreamPrompts.get("ws-1").set(prompts("review", "triage")));

        List<Map<String, Object>> messages = messages(listen(20, Map.of("promptsListChanged", true,
                "toolsListChanged", true)));

        assertThat(acknowledged(messages)).isEqualTo(Map.of("toolsListChanged", true, "promptsListChanged", true));
        List<Map<String, Object>> changes = changes(messages);
        assertThat(changes).extracting(m -> m.get("method")).containsExactly("notifications/prompts/list_changed");
        assertThat(subscriptionMeta(changes.get(0))).containsEntry("io.modelcontextprotocol/subscriptionId", 20);
        assertThat(meters.counter("mcp_subscription_notifications_total", "type", "prompts_list_changed").count())
                .isEqualTo(1.0);
        assertThat(audited(McpSubscriptions.CLOSED_EVENT).get(0).payload()).containsEntry("notifications_sent", 1);
    }

    @Test
    void aResourceListChangedUpstreamIsNotifiedOnce() throws Exception {
        properties.setMaxLifetime(Duration.ofMillis(600));
        upstreamResources.put("ws-1", new AtomicReference<>(resources("file:///a")));
        later(150, () -> upstreamResources.get("ws-1").set(List.of()));

        List<Map<String, Object>> messages = messages(listen(21, Map.of("resourcesListChanged", true,
                "promptsListChanged", true)));

        // The server offers resources but no prompts: only the resource list is acknowledged.
        assertThat(acknowledged(messages)).isEqualTo(Map.of("resourcesListChanged", true));
        assertThat(changes(messages)).extracting(m -> m.get("method"))
                .containsExactly("notifications/resources/list_changed");
    }

    @Test
    void aSubscribedResourceThatChangesIsNotifiedWithTheGatewayUri() throws Exception {
        properties.setMaxLifetime(Duration.ofMillis(600));
        upstreamContents.put("file:///a", "one");
        upstreamContents.put("file:///b", "two");
        later(150, () -> upstreamContents.put("file:///b", "three"));

        List<Map<String, Object>> messages = messages(listen(22, Map.of("resourceSubscriptions",
                List.of("dvara-mcp://github/file:///a", "dvara-mcp://github/file:///b"))));

        assertThat(acknowledged(messages)).isEqualTo(Map.of("resourceSubscriptions",
                List.of("dvara-mcp://github/file:///a", "dvara-mcp://github/file:///b")));
        List<Map<String, Object>> changes = changes(messages);
        assertThat(changes).extracting(m -> m.get("method")).containsExactly("notifications/resources/updated");
        assertThat(map(changes.get(0).get("params"))).containsEntry("uri", "dvara-mcp://github/file:///b");
        assertThat(subscriptionMeta(changes.get(0))).containsEntry("io.modelcontextprotocol/subscriptionId", 22);
        // The URIs are never recorded.
        assertThat(audited(McpSubscriptions.OPENED_EVENT).get(0).payload().toString()).doesNotContain("file:///");
    }

    @Test
    void aCallerOfAnotherWorkspaceDoesNotHearOfTheChangeNorReadTheResource() throws Exception {
        properties.setMaxLifetime(Duration.ofMillis(600));
        when(servers.findByWorkspaceId("ws-2")).thenReturn(List.of(McpServer.builder().serverId("jira")
                .workspaceId("ws-2").status(McpServerStatus.ACTIVE).build()));
        upstreamPrompts.put("ws-1", new AtomicReference<>(prompts("review")));
        upstreamPrompts.put("ws-2", new AtomicReference<>(prompts("ticket")));
        upstreamContents.put("file:///a", "one");
        later(150, () -> {
            upstreamPrompts.get("ws-1").set(prompts("review", "triage"));
            upstreamContents.put("file:///a", "two");
        });
        Map<String, Object> asked = Map.of("promptsListChanged", true,
                "resourceSubscriptions", List.of("dvara-mcp://github/file:///a"));
        CompletableFuture<MockHttpServletResponse> other = CompletableFuture.supplyAsync(() -> {
            try {
                return post(servlet, 31, "subscriptions/listen", listenParams(asked), V, List.of(), "ws-2", "key_2");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        List<Map<String, Object>> mine = messages(listen(30, asked));
        List<Map<String, Object>> theirs = messages(other.get(5, TimeUnit.SECONDS));

        assertThat(changes(mine)).extracting(m -> m.get("method"))
                .containsExactlyInAnyOrder("notifications/prompts/list_changed", "notifications/resources/updated");
        // The other workspace has its own prompts, so it listens to those, and cannot read ws-1's resource.
        assertThat(acknowledged(theirs)).isEqualTo(Map.of("promptsListChanged", true));
        assertThat(changes(theirs)).isEmpty();
    }

    @Test
    void whatNoServerOffersIsNotAcknowledgedAndNeverSent() throws Exception {
        List<Map<String, Object>> messages = messages(listen(23, Map.of("promptsListChanged", true,
                "resourcesListChanged", true)));

        assertThat(acknowledged(messages)).isEqualTo(Map.of());
        assertThat(changes(messages)).isEmpty();
        assertThat(audited(McpSubscriptions.OPENED_EVENT).get(0).payload()).containsEntry("honoured", List.of());
    }

    @Test
    void onlyTheResourcesTheCallerCanReadAreAcknowledged() throws Exception {
        upstreamContents.put("file:///a", "one");

        List<Map<String, Object>> messages = messages(listen(24, Map.of("resourceSubscriptions", List.of(
                "dvara-mcp://github/file:///a", "dvara-mcp://github/file:///missing", "file:///a",
                "dvara-mcp://other/file:///a"))));

        assertThat(acknowledged(messages)).isEqualTo(Map.of("resourceSubscriptions",
                List.of("dvara-mcp://github/file:///a")));
    }

    @Test
    void theResourceLimitBoundsTheAcknowledgment() throws Exception {
        properties.setMaxResourceSubscriptions(1);
        properties.setUpstreamPollInterval(Duration.ofHours(1));
        upstreamContents.put("file:///a", "one");
        upstreamContents.put("file:///b", "two");

        List<Map<String, Object>> messages = messages(listen(25, Map.of("resourceSubscriptions",
                List.of("dvara-mcp://github/file:///a", "dvara-mcp://github/file:///b"))));

        assertThat(acknowledged(messages)).isEqualTo(Map.of("resourceSubscriptions",
                List.of("dvara-mcp://github/file:///a")));
        // The URI over the limit is never read.
        assertThat(upstreamReads.get("resources/read")).hasValue(1);
    }

    @Test
    void streamsOfOneCallerShareOneUpstreamReadPerInterval() throws Exception {
        properties.setUpstreamPollInterval(Duration.ofHours(1));
        properties.setMaxLifetime(Duration.ofMillis(100));
        upstreamPrompts.put("ws-1", new AtomicReference<>(prompts("review")));

        listen(26, Map.of("promptsListChanged", true));
        listen(27, Map.of("promptsListChanged", true));
        assertThat(upstreamReads.get("prompts/list")).hasValue(1);

        // Another key of the same workspace reads for itself: its governance may differ.
        post(servlet, 28, "subscriptions/listen", listenParams(Map.of("promptsListChanged", true)), V, List.of(),
                "ws-1", "other_key");
        assertThat(upstreamReads.get("prompts/list")).hasValue(2);
    }

    @Test
    void aFailedUpstreamReadIsNotTakenForAChange() throws Exception {
        properties.setMaxLifetime(Duration.ofMillis(600));
        upstreamPrompts.put("ws-1", new AtomicReference<>(prompts("review")));
        later(150, () -> failNext.set(5));

        List<Map<String, Object>> messages = messages(listen(29, Map.of("promptsListChanged", true)));

        assertThat(upstreamReads.get("prompts/list").get()).isGreaterThan(6);
        assertThat(changes(messages)).isEmpty();
    }

    // ── Governance during the stream ─────────────────────────────────────────────────────────────

    @Test
    void aRevokedCredentialEndsTheStreamWithAnError() throws Exception {
        callerRefusal.set("MCP_AUTH_REVOKED");

        List<Map<String, Object>> messages = messages(listen(8, Map.of("toolsListChanged", true)));

        Map<String, Object> last = messages.get(messages.size() - 1);
        assertThat(last.get("id")).isEqualTo(8);
        assertThat(map(last.get("error"))).containsEntry("code", -32001);
        assertThat(map(map(last.get("error")).get("data"))).containsEntry("dvara_code", "MCP_AUTH_REVOKED");
        assertThat(audited(McpSubscriptions.CLOSED_EVENT).get(0).payload())
                .containsEntry("reason", "credential_refused");
    }

    @Test
    void aSuspendedWorkspaceEndsTheStreamWithAnError() throws Exception {
        callerRefusal.set("MCP_WORKSPACE_SUSPENDED");

        List<Map<String, Object>> messages = messages(listen(9, Map.of("toolsListChanged", true)));

        Map<String, Object> last = messages.get(messages.size() - 1);
        assertThat(map(map(last.get("error")).get("data"))).containsEntry("dvara_code", "MCP_WORKSPACE_SUSPENDED");
        assertThat(audited(McpSubscriptions.CLOSED_EVENT).get(0).payload())
                .containsEntry("reason", "workspace_suspended");
    }

    @Test
    void aKeyWithoutTheReadScopeCannotOpenAStream() throws Exception {
        MockHttpServletResponse response = post(servlet, 10, "subscriptions/listen",
                listenParams(Map.of("toolsListChanged", true)), V, List.of("mcp:call"));

        assertThat(response.getContentType()).doesNotStartWith("text/event-stream");
        assertThat(map(JSON.readValue(response.getContentAsString(), Map.class).get("error")))
                .containsEntry("code", -32001);
        verify(audit, never()).write(any());
    }

    @Test
    void aRequestWithoutANotificationFilterIsMalformed() throws Exception {
        MockHttpServletResponse response = listen(11, null);

        assertThat(response.getStatus()).isEqualTo(400);
        Map<String, Object> error = map(JSON.readValue(response.getContentAsString(), Map.class).get("error"));
        assertThat(error).containsEntry("code", -32602);
    }

    // ── Bounds ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void overThePerWorkspaceLimitAStreamIsRefusedAndAudited() throws Exception {
        properties.setMaxStreamsPerWorkspace(1);
        properties.setMaxLifetime(Duration.ofSeconds(5));
        McpSubscriptions subscriptions = subscriptionsOf(servlet);
        CompletableFuture<MockHttpServletResponse> first = CompletableFuture.supplyAsync(() -> {
            try {
                return listen(1, Map.of("toolsListChanged", true));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (subscriptions.openStreams() != 1 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(subscriptions.openStreams()).isEqualTo(1);

        MockHttpServletResponse second = listen(2, Map.of("toolsListChanged", true));

        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(map(map(JSON.readValue(second.getContentAsString(), Map.class).get("error")).get("data")))
                .containsEntry("dvara_code", "MCP_SUBSCRIPTION_LIMIT");
        assertThat(audited(McpSubscriptions.REFUSED_EVENT).get(0).payload())
                .containsEntry("reason", "limit_workspace");
        // Stopping the pod ends the open stream cleanly, with its completion result.
        servlet.destroy();
        List<Map<String, Object>> messages = messages(first.get(5, TimeUnit.SECONDS));
        assertThat(map(messages.get(messages.size() - 1).get("result"))).containsEntry("resultType", "complete");
        assertThat(subscriptions.openStreams()).isZero();
        assertThat(audited(McpSubscriptions.CLOSED_EVENT).get(0).payload()).containsEntry("reason", "shutdown");
    }

    @Test
    void overThePerPodLimitAStreamIsRefused() throws Exception {
        properties.setMaxStreams(0);

        MockHttpServletResponse response = listen(1, Map.of("toolsListChanged", true));

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(audited(McpSubscriptions.REFUSED_EVENT).get(0).payload()).containsEntry("reason", "limit_pod");
        assertThat(subscriptionsOf(servlet).openStreams()).isZero();
    }

    @Test
    void afterShutdownNoStreamIsOpened() throws Exception {
        servlet.destroy();

        MockHttpServletResponse response = listen(1, Map.of("toolsListChanged", true));

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(map(map(JSON.readValue(response.getContentAsString(), Map.class).get("error")).get("data")))
                .containsEntry("dvara_code", "MCP_SUBSCRIPTION_UNAVAILABLE");
    }

    // ── Per revision, and the capability ────────────────────────────────────────────────────────

    @Test
    void onAHandshakeRevisionListenIsNotServedHere() throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("_meta", meta("2025-11-25"));
        params.put("notifications", Map.of("toolsListChanged", true));

        post(servlet, 12, "subscriptions/listen", params, "2025-11-25", List.of());

        // It goes to the SDK transport, which knows no such method; no stream is opened and nothing is audited.
        verify(transport).service(any(), any());
        verify(audit, never()).write(any());
    }

    @Test
    void withSubscriptionsOffListenIsNotFound() throws Exception {
        MockHttpServletResponse response = post(servlet(false), 13, "subscriptions/listen",
                listenParams(Map.of("toolsListChanged", true)), V, List.of());

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(map(JSON.readValue(response.getContentAsString(), Map.class).get("error")))
                .containsEntry("code", -32601);
    }

    @Test
    void discoverOn20260728StatesToolListChangesOnlyWhenListenIsServed() throws Exception {
        Map<String, Object> params = Map.of("_meta", meta(V));

        Map<?, ?> served = JSON.readValue(post(servlet, 14, "server/discover", params, V, List.of())
                .getContentAsString(), Map.class);
        assertThat(map(map(map(served.get("result")).get("capabilities")).get("tools")))
                .containsEntry("listChanged", true);
        // The stream also carries prompt-list, resource-list and resource changes.
        assertThat(map(map(map(served.get("result")).get("capabilities")).get("prompts")))
                .containsEntry("listChanged", true);
        assertThat(map(map(map(served.get("result")).get("capabilities")).get("resources")))
                .containsEntry("listChanged", true).containsEntry("subscribe", true);

        handler.setToolsListChangedOffered(false);
        Map<?, ?> off = JSON.readValue(post(servlet(false), 15, "server/discover", params, V, List.of())
                .getContentAsString(), Map.class);
        assertThat(map(map(map(off.get("result")).get("capabilities")).get("tools")))
                .containsEntry("listChanged", false);
        assertThat(map(map(map(off.get("result")).get("capabilities")).get("prompts")))
                .containsEntry("listChanged", false);
        assertThat(map(map(map(off.get("result")).get("capabilities")).get("resources")))
                .containsEntry("listChanged", false).containsEntry("subscribe", false);
    }

    @Test
    void onAHandshakeRevisionInitializeStillStatesNoListChanges() throws Exception {
        var context = io.modelcontextprotocol.common.McpTransportContext.create(Map.of(
                DvaraNativeMcpHandler.WORKSPACE_KEY, "ws-1", DvaraNativeMcpHandler.PROTOCOL_KEY, "2025-11-25"));
        var init = new io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest("2.0", "initialize", 16, Map.of(
                "protocolVersion", "2025-11-25", "capabilities", Map.of(),
                "clientInfo", Map.of("name", "c", "version", "1")));

        Map<?, ?> result = JSON.convertValue(handler.handleRequest(context, init).block().result(), Map.class);

        // There is no stream on a handshake revision, so nothing is promised there.
        assertThat(map(map(result.get("capabilities")).get("tools"))).containsEntry("listChanged", false);
        assertThat(map(map(result.get("capabilities")).get("prompts"))).containsEntry("listChanged", false);
        assertThat(map(map(result.get("capabilities")).get("resources"))).containsEntry("listChanged", false)
                .containsEntry("subscribe", false);
    }

    private static McpSubscriptions subscriptionsOf(NativeMcpServlet servlet) throws Exception {
        var field = NativeMcpServlet.class.getDeclaredField("subscriptions");
        field.setAccessible(true);
        return (McpSubscriptions) field.get(servlet);
    }
}
