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
package com.dvarahq.mcp.core.input;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.filter.McpArgumentsSizeFilter;
import com.dvarahq.mcp.core.filter.McpPolicyFilter;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A workspace can let the model the gateway calls for a server's sampling request use that server's tools. The model
 * never gets more than the caller has: each tool the server offers must be one the caller may call, and each tool call
 * the model asks for goes through the same filters as a {@code tools/call} of that tool before the server sees it.
 * The checks here are the real filters ({@link McpPolicyFilter}, {@link McpArgumentsSizeFilter}) and stand-ins for the
 * registry, so a change to a filter shows up here too.
 */
class McpSamplingToolUseTest {

    private static final Map<String, Object> WEATHER = Map.of("name", "get_weather", "description", "Weather",
            "inputSchema", Map.of("type", "object"));

    private AuditWriter audit;
    private WorkspaceRepository workspaces;
    private PolicyEngine samplingPolicy;
    private PolicyEngine toolPolicy;
    private RecordingExecutor executor;
    private final Set<String> callable = new java.util.HashSet<>(Set.of("summarise", "get_weather"));
    private final List<McpRequest> checked = new ArrayList<>();
    private final List<McpFilter> filters = new ArrayList<>();
    private McpInputRequestFilter filter;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        workspaces = mock(WorkspaceRepository.class);
        settings(Map.of("mcp.input_requests.sampling", "gateway", "mcp.input_requests.sampling.model", "ws-model",
                "mcp.input_requests.sampling.tools", "allow"));
        samplingPolicy = mock(PolicyEngine.class);
        when(samplingPolicy.evaluate(any(), any())).thenReturn(PolicyDecision.ALLOW);
        toolPolicy = mock(PolicyEngine.class);
        when(toolPolicy.evaluate(any(), any())).thenReturn(PolicyDecision.ALLOW);
        executor = new RecordingExecutor();
        filters.add(new Registry());
        filters.add(new McpArgumentsSizeFilter(64, null, null, null));
        filters.add(new McpPolicyFilter(toolPolicy, null, ObservationRegistry.NOOP));
        filters.add(new Redactor());
        filters.add(new NotOptedIn());
        filter = new McpInputRequestFilter(new McpInputRequestProperties(), workspaces, samplingPolicy, audit,
                executor, new McpSampledToolChecks(() -> filters, null));
    }

    private void settings(Map<String, Object> metadata) {
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(
                Workspace.builder().id("ws-a").name("a").status(WorkspaceStatus.ACTIVE).metadata(metadata).build()));
    }

    /** Stands in for the registry: the caller may call only the tools in {@code callable}. */
    private final class Registry implements McpFilter {
        @Override
        public McpResponse filter(McpRequest request, McpFilterChain chain) {
            checked.add(request);
            if (!callable.contains(request.getToolName())) {
                return McpResponse.builder().httpStatus(404).errorCode("TOOL_NOT_FOUND")
                        .errorMessage("No such tool").body(Map.of()).build();
            }
            return chain.doFilter(request);
        }

        @Override
        public int order() {
            return 400;
        }

        @Override
        public boolean checksSampledToolOffers() {
            return true;
        }

        @Override
        public boolean checksSampledToolCalls() {
            return true;
        }
    }

    /** Stands in for the PII scan: rewrites an e-mail address in the arguments. */
    private static final class Redactor implements McpFilter {
        @Override
        @SuppressWarnings("unchecked")
        public McpResponse filter(McpRequest request, McpFilterChain chain) {
            Map<String, Object> args = (Map<String, Object>) request.getBody().get("arguments");
            if (args != null && "a@b.example".equals(args.get("email"))) {
                Map<String, Object> body = new LinkedHashMap<>(request.getBody());
                body.put("arguments", Map.of("email", "[EMAIL]"));
                request.setBody(body);
            }
            return chain.doFilter(request);
        }

        @Override
        public int order() {
            return 600;
        }

        @Override
        public boolean checksSampledToolCalls() {
            return true;
        }
    }

    /** A filter that does not check sampled tools: it must never see one (it would send the call). */
    private static final class NotOptedIn implements McpFilter {
        @Override
        public McpResponse filter(McpRequest request, McpFilterChain chain) {
            throw new AssertionError("a sampled tool check reached a filter that did not opt in");
        }

        @Override
        public int order() {
            return 800;
        }
    }

    private static McpRequest call() {
        return McpRequest.builder().workspaceId("ws-a").serverId("stub-a").operation("tools/call")
                .toolName("summarise").traceId("trace-1").sessionId("sess-1")
                .apiKey("dvara_live_key").apiKeyId("key-1").authMethod("api_key")
                .body(new LinkedHashMap<>(Map.of("name", "summarise", "arguments", Map.of("doc", "d1"))))
                .build();
    }

    private static Map<String, Object> sampling(List<Object> messages, Map<String, Object> extra) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("messages", messages);
        params.put("maxTokens", 100);
        params.putAll(extra);
        return Map.of("method", "sampling/createMessage", "params", params);
    }

    private static Map<String, Object> withTools() {
        return sampling(List.of(Map.of("role", "user",
                "content", Map.of("type", "text", "text", "Weather in Paris?"))),
                Map.of("tools", List.of(WEATHER), "toolChoice", Map.of("mode", "auto")));
    }

    private static McpResponse inputRequired(Map<String, Object> request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resultType", "input_required");
        body.put("inputRequests", Map.of("s1", request));
        body.put("requestState", "st");
        return McpResponse.builder().httpStatus(200).body(body).latencyMs(5).build();
    }

    private static McpResponse done() {
        return McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "Sunny.")))).build();
    }

    private static final class StubServer implements McpFilterChain {
        final List<Map<String, Object>> bodies = new ArrayList<>();
        final List<Boolean> toolsDeclared = new ArrayList<>();
        final Function<Integer, McpResponse> answers;

        StubServer(Function<Integer, McpResponse> answers) {
            this.answers = answers;
        }

        @Override
        public McpResponse doFilter(McpRequest request) {
            bodies.add(new LinkedHashMap<>(request.getBody()));
            toolsDeclared.add(request.isSamplingToolsByGateway());
            return answers.apply(bodies.size());
        }
    }

    private static final class RecordingExecutor implements McpSamplingExecutor {
        final List<Call> calls = new ArrayList<>();
        Function<Integer, Outcome> answers = n -> toolUse("get_weather", Map.of("city", "Paris"));

        @Override
        public Outcome complete(McpRequest request, Call call) {
            calls.add(call);
            return answers.apply(calls.size());
        }
    }

    private static McpSamplingExecutor.Outcome toolUse(String tool, Map<String, Object> input) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "tool_use");
        block.put("id", "call_1");
        block.put("name", tool);
        block.put("input", input);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        result.put("content", new ArrayList<>(List.of(block)));
        result.put("model", "m-1");
        result.put("stopReason", "toolUse");
        return new McpSamplingExecutor.Outcome(200, result, null, null, 30);
    }

    private List<AuditEvent> events(String type) {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(captor.capture());
        return captor.getAllValues().stream().filter(e -> e.eventType().equals(type)).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstRequest(AuditEvent event) {
        return ((List<Map<String, Object>>) event.payload().get("input_requests")).get(0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toolUseSent(StubServer server) {
        Map<String, Object> responses = (Map<String, Object>) server.bodies.get(1).get("inputResponses");
        Map<String, Object> result = (Map<String, Object>) responses.get("s1");
        return (Map<String, Object>) ((List<Object>) result.get("content")).get(0);
    }

    // --- the main scenario ------------------------------------------------------------------------

    @Test
    void theModelGetsTheOfferedTools_andItsCheckedToolCallGoesBackToTheServer() {
        StubServer server = new StubServer(n -> n == 1 ? inputRequired(withTools()) : done());

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(server.toolsDeclared.get(0)).as("sampling.tools declared").isTrue();
        McpSamplingExecutor.Call modelCall = executor.calls.get(0);
        assertThat(modelCall.toolChoice()).isEqualTo("auto");
        assertThat(modelCall.tools()).singleElement().satisfies(t -> assertThat(t)
                .containsEntry("type", "function")
                .containsEntry("function", Map.of("name", "get_weather", "description", "Weather",
                        "parameters", Map.of("type", "object"))));
        assertThat(toolUseSent(server)).containsEntry("name", "get_weather")
                .containsEntry("input", Map.of("city", "Paris"));
        // Checked as the caller's own tools/call of that tool on that server: the offer, then the call.
        assertThat(checked).hasSize(2).allSatisfy(c -> {
            assertThat(c.getOperation()).isEqualTo("tools/call");
            assertThat(c.getToolName()).isEqualTo("get_weather");
            assertThat(c.getServerId()).isEqualTo("stub-a");
            assertThat(c.getApiKeyId()).isEqualTo("key-1");
        });
        assertThat(checked.get(0).getSampledToolCheck()).isEqualTo(McpRequest.SAMPLED_TOOL_OFFER);
        assertThat(checked.get(1).getSampledToolCheck()).isEqualTo(McpRequest.SAMPLED_TOOL_CALL);
        AuditEvent toolCall = events("MCP_SAMPLING_TOOL_CALL").get(0);
        assertThat(toolCall.payload()).containsEntry("sampled_tool_name", "get_weather")
                .containsEntry("tool_use_id", "call_1").containsEntry("outcome", "allowed");
        assertThat(firstRequest(events("MCP_INPUT_REQUESTED").get(0)))
                .containsEntry("tools", List.of("get_weather")).containsEntry("decision", "fulfilled");
    }

    @Test
    void theServersToolResultsReachTheModelAsToolMessages() {
        Map<String, Object> second = sampling(List.of(
                Map.of("role", "user", "content", Map.of("type", "text", "text", "Weather in Paris?")),
                Map.of("role", "assistant", "content", List.of(Map.of("type", "tool_use", "id", "call_1",
                        "name", "get_weather", "input", Map.of("city", "Paris")))),
                Map.of("role", "user", "content", List.of(Map.of("type", "tool_result", "toolUseId", "call_1",
                        "content", List.of(Map.of("type", "text", "text", "18C, sunny")))))),
                Map.of("tools", List.of(WEATHER)));
        executor.answers = n -> n == 1 ? toolUse("get_weather", Map.of("city", "Paris"))
                : new McpSamplingExecutor.Outcome(200, Map.of("role", "assistant",
                        "content", Map.of("type", "text", "text", "Sunny, 18C."), "model", "m-1",
                        "stopReason", "endTurn"), null, null, 10);
        StubServer server = new StubServer(n -> n == 1 ? inputRequired(withTools())
                : n == 2 ? inputRequired(second) : done());

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        List<Map<String, Object>> messages = executor.calls.get(1).messages();
        assertThat(messages.get(1)).containsEntry("role", "assistant").containsKey("tool_calls");
        assertThat(messages.get(2)).isEqualTo(Map.of("role", "tool", "tool_call_id", "call_1",
                "content", "18C, sunny"));
    }

    @Test
    void aCheckThatRewritesTheArguments_isWhatTheServerReceives() {
        executor.answers = n -> toolUse("get_weather", Map.of("email", "a@b.example"));
        StubServer server = new StubServer(n -> n == 1 ? inputRequired(withTools()) : done());

        filter.filter(call(), server);

        assertThat(toolUseSent(server)).containsEntry("input", Map.of("email", "[EMAIL]"));
        assertThat(events("MCP_SAMPLING_TOOL_CALL").get(0).payload()).containsEntry("arguments_rewritten", true);
    }

    // --- A1: tools while tool use is off ------------------------------------------------------------

    @Test
    void withoutTheToolsSetting_aRequestWithToolsIsRefusedBeforeAnyModelCall() {
        settings(Map.of("mcp.input_requests.sampling", "gateway", "mcp.input_requests.sampling.model", "ws-model"));
        StubServer server = new StubServer(n -> inputRequired(withTools()));

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(server.toolsDeclared).containsExactly(false);
        assertThat(executor.calls).isEmpty();
        assertThat(checked).isEmpty();
        assertThat(firstRequest(events("MCP_INPUT_REQUESTED").get(0)))
                .containsEntry("reason", "tools_not_permitted");
    }

    @Test
    void aMistypedToolsValue_refusesToo() {
        settings(Map.of("mcp.input_requests.sampling", "gateway", "mcp.input_requests.sampling.model", "ws-model",
                "mcp.input_requests.sampling.tools", "yes"));

        McpResponse response = filter.filter(call(), new StubServer(n -> inputRequired(withTools())));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).isEmpty();
    }

    @Test
    void withoutToolChecks_toolUseIsNeverDeclared_whateverTheWorkspaceSays() {
        filter = new McpInputRequestFilter(new McpInputRequestProperties(), workspaces, samplingPolicy, audit,
                executor);
        StubServer server = new StubServer(n -> inputRequired(withTools()));

        McpResponse response = filter.filter(call(), server);

        assertThat(server.toolsDeclared).containsExactly(false);
        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).isEmpty();
    }

    // --- A2: an offered tool the caller may not call -------------------------------------------------

    @Test
    void anOfferedToolTheCallerMayNotCall_refusesTheWholeRequestBeforeAnyModelCall() {
        callable.remove("get_weather");
        StubServer server = new StubServer(n -> inputRequired(withTools()));

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(response.getErrorMessage()).contains("a tool the caller may not call");
        assertThat(executor.calls).isEmpty();
        assertThat(server.bodies).hasSize(1);
        assertThat(firstRequest(events("MCP_INPUT_REQUESTED").get(0)))
                .containsEntry("reason", "tool_not_permitted").containsEntry("refused_tool", "get_weather");
    }

    // --- A3: a model tool call that fails a check ----------------------------------------------------

    @Test
    void aToolAPolicyDenies_isNeverOfferedToTheModel_theRequestIsRefusedBeforeAnyModelCall() {
        when(toolPolicy.evaluate(any(), any())).thenReturn(PolicyDecision.deny("no weather lookups"));
        StubServer server = new StubServer(n -> inputRequired(withTools()));

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).as("no model call").isEmpty();
        assertThat(server.bodies).hasSize(1);
        assertThat(firstRequest(events("MCP_INPUT_REQUESTED").get(0)))
                .containsEntry("reason", "tool_not_permitted").containsEntry("refused_tool", "get_weather");
    }

    @Test
    void aToolCallPolicyDenies_endsTheCallerRequest_andTheServerGetsNoAnswer() {
        // A rule that needs the call's arguments: it cannot judge the offer, and denies the model's call.
        when(toolPolicy.evaluate(any(), any())).thenAnswer(inv -> {
            com.dvarahq.core.policy.PolicyContext context = inv.getArgument(0);
            return Boolean.TRUE.equals(context.attributes().get(
                    com.dvarahq.gateway.policy.McpArgRule.ARGUMENTS_NOT_YET_KNOWN))
                    ? PolicyDecision.ALLOW : PolicyDecision.deny("no weather lookups");
        });
        StubServer server = new StubServer(n -> n == 1 ? inputRequired(withTools()) : done());

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_TOOL_CALL_REFUSED");
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorMessage()).contains("get_weather").contains("MCP_POLICY_DENIED");
        assertThat(server.bodies).as("nothing went back to the server").hasSize(1);
        assertThat(events("MCP_SAMPLING_TOOL_CALL").get(0).payload()).containsEntry("outcome", "refused")
                .containsEntry("check_error_code", "MCP_POLICY_DENIED");
        assertThat(events("MCP_INPUT_REQUESTED").get(0).payload())
                .containsEntry("error_code", "MCP_SAMPLING_TOOL_CALL_REFUSED");
    }

    @Test
    void toolCallArgumentsOverTheLimit_areRefusedByTheSameCheckAsATool() {
        executor.answers = n -> toolUse("get_weather", Map.of("city", "x".repeat(200)));
        StubServer server = new StubServer(n -> n == 1 ? inputRequired(withTools()) : done());

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_TOOL_CALL_REFUSED");
        assertThat(response.getHttpStatus()).isEqualTo(413);
        assertThat(server.bodies).hasSize(1);
    }

    @Test
    void aCallOfAToolTheServerDidNotOffer_isRefused() {
        executor.answers = n -> toolUse("summarise", Map.of());
        StubServer server = new StubServer(n -> n == 1 ? inputRequired(withTools()) : done());

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_TOOL_CALL_REFUSED");
        assertThat(events("MCP_SAMPLING_TOOL_CALL").get(0).payload())
                .containsEntry("check_error_code", "MCP_SAMPLING_TOOL_NOT_OFFERED");
        assertThat(server.bodies).hasSize(1);
    }

    @Test
    void aCheckThatThrows_isARefusalToo() {
        filters.add(new McpFilter() {
            @Override
            public McpResponse filter(McpRequest request, McpFilterChain chain) {
                throw new GatewayException("MCP_SESSION_KILLED", "The session was ended.");
            }

            @Override
            public int order() {
                return 420;
            }

            @Override
            public boolean checksSampledToolCalls() {
                return true;
            }
        });
        StubServer server = new StubServer(n -> n == 1 ? inputRequired(withTools()) : done());

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_TOOL_CALL_REFUSED");
        assertThat(server.bodies).hasSize(1);
    }

    @Test
    void aToolCallARuleWouldHoldForAPerson_isRefused() {
        when(toolPolicy.evaluate(any(), any())).thenReturn(
                PolicyDecision.approvalRequired("needs a person", "p1", "r1", List.of()));
        com.dvarahq.mcp.core.filter.McpApprovalHolds holds =
                new com.dvarahq.mcp.core.filter.McpApprovalHolds(null, null, false);
        filter = new McpInputRequestFilter(new McpInputRequestProperties(), workspaces, samplingPolicy, audit,
                executor, new McpSampledToolChecks(() -> filters, holds));
        StubServer server = new StubServer(n -> n == 1 ? inputRequired(withTools()) : done());

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_TOOL_CALL_REFUSED");
        assertThat(events("MCP_SAMPLING_TOOL_CALL").get(0).payload())
                .containsEntry("check_error_code", McpSampledToolChecks.APPROVAL_REQUIRED);
        assertThat(server.bodies).hasSize(1);
    }
}
