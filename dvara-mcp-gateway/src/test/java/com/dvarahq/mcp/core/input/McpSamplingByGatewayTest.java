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
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A workspace can have the gateway answer a tool server's {@code sampling/createMessage} input request itself,
 * through the LLM plane, instead of refusing it. The failure modes are an ungoverned model call and a server that
 * escalates (picks the model, asks for tools or other servers' context, loops), so each is asserted: the default is the
 * 1.8.5 refusal, every refusal happens before any model call, the model is the workspace's, and a refused model call
 * ends the tool call without anything reaching the server.
 */
class McpSamplingByGatewayTest {

    private static final String PROMPT = "What is the capital of France?";

    private AuditWriter audit;
    private WorkspaceRepository workspaces;
    private PolicyEngine policy;
    private McpInputRequestProperties properties;
    private RecordingExecutor executor;
    private McpInputRequestFilter filter;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        workspaces = mock(WorkspaceRepository.class);
        settings(Map.of("mcp.input_requests.sampling", "gateway",
                "mcp.input_requests.sampling.model", "ws-model"));
        policy = mock(PolicyEngine.class);
        when(policy.evaluate(any(), any())).thenReturn(PolicyDecision.ALLOW);
        properties = new McpInputRequestProperties();
        executor = new RecordingExecutor();
        filter = new McpInputRequestFilter(properties, workspaces, policy, audit, executor);
    }

    private void settings(Map<String, Object> metadata) {
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(
                Workspace.builder().id("ws-a").name("a").status(WorkspaceStatus.ACTIVE).metadata(metadata).build()));
    }

    private static McpRequest call(String operation) {
        return McpRequest.builder().workspaceId("ws-a").serverId("stub-a").operation(operation)
                .toolName("summarise").traceId("trace-1").sessionId("sess-1")
                .apiKey("dvara_live_key").apiKeyId("key-1").authMethod("api_key")
                .body(new LinkedHashMap<>(Map.of("name", "summarise", "arguments", Map.of("doc", "d1"))))
                .build();
    }

    private static McpRequest call() {
        return call("tools/call");
    }

    private static Map<String, Object> sampling(Map<String, Object> extra) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("messages", List.of(Map.of("role", "user", "content", Map.of("type", "text", "text", PROMPT))));
        params.put("systemPrompt", "Be brief.");
        params.put("modelPreferences", Map.of("hints", List.of(Map.of("name", "claude-3-sonnet")),
                "intelligencePriority", 0.9));
        params.put("maxTokens", 100);
        params.putAll(extra);
        return Map.of("method", "sampling/createMessage", "params", params);
    }

    private static McpResponse inputRequired(Map<String, Object> requests, String state) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resultType", "input_required");
        body.put("inputRequests", requests);
        if (state != null) {
            body.put("requestState", state);
        }
        return McpResponse.builder().httpStatus(200).body(body).latencyMs(5).build();
    }

    private static McpResponse finalResult() {
        return McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "Summary: Paris.")))).build();
    }

    /** A server stub: the answer for each round trip, and the bodies and capabilities it was sent. */
    private static final class StubServer implements McpFilterChain {
        final List<Map<String, Object>> bodies = new ArrayList<>();
        final List<Boolean> samplingDeclared = new ArrayList<>();
        final List<String> operations = new ArrayList<>();
        final Function<Integer, McpResponse> answers;

        StubServer(Function<Integer, McpResponse> answers) {
            this.answers = answers;
        }

        @Override
        public McpResponse doFilter(McpRequest request) {
            bodies.add(new HashMap<>(request.getBody()));
            samplingDeclared.add(request.isSamplingByGateway());
            operations.add(request.getOperation());
            return answers.apply(bodies.size());
        }
    }

    /** An LLM plane stub: the calls it was asked to make, and what it answers. */
    private static final class RecordingExecutor implements McpSamplingExecutor {
        final List<Call> calls = new ArrayList<>();
        Outcome answer = new Outcome(200, Map.of("role", "assistant",
                "content", Map.of("type", "text", "text", "Paris."), "model", "gpt-4o-mini-2024", "stopReason",
                "endTurn"), null, null, 42);

        @Override
        public Outcome complete(McpRequest request, Call call) {
            calls.add(call);
            return answer;
        }
    }

    private List<AuditEvent> events() {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(captor.capture());
        return captor.getAllValues();
    }

    private AuditEvent event(String type) {
        return events().stream().filter(e -> e.eventType().equals(type)).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstRequest(AuditEvent event) {
        return ((List<Map<String, Object>>) event.payload().get("input_requests")).get(0);
    }

    // --- the default is unchanged ---------------------------------------------------------------

    @Test
    void withoutTheWorkspaceSetting_samplingIsRefusedAsIn185_andNoModelCallIsMade() {
        settings(Map.of());
        StubServer server = new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), "st"));
        McpRequest refusedCall = call();

        McpResponse response = filter.filter(refusedCall, server);
        assertThat(refusedCall.isSamplingAnswered()).as("no model answer, no mark").isFalse();

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(executor.calls).isEmpty();
        assertThat(server.bodies).hasSize(1);
        assertThat(server.samplingDeclared).containsExactly(false);
        assertThat(firstRequest(event("MCP_INPUT_REQUESTED"))).containsEntry("reason", "sampling_refused");
    }

    @Test
    void aValueOtherThanGateway_refuses() {
        settings(Map.of("mcp.input_requests.sampling", "allow", "mcp.input_requests.sampling.model", "m"));

        McpResponse response = filter.filter(call(),
                new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).isEmpty();
    }

    // --- answered through the LLM plane ---------------------------------------------------------

    @Test
    void whenOptedIn_theGatewayMakesTheModelCallAndRetriesTheServer_soTheCallerSeesOneCall() {
        StubServer server = new StubServer(n -> n == 1
                ? inputRequired(Map.of("s1", sampling(Map.of())), "opaque-state") : finalResult());
        McpRequest request = call();
        Map<String, Object> callerBody = request.getBody();

        McpResponse response = filter.filter(request, server);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(String.valueOf(response.getBody())).contains("Summary: Paris.");
        // The server was told the gateway takes sampling, and got one retry with the answer and its own state.
        assertThat(server.samplingDeclared).containsExactly(true, true);
        assertThat(server.bodies).hasSize(2);
        assertThat(server.bodies.get(0)).doesNotContainKeys("inputResponses", "requestState");
        assertThat(server.bodies.get(1)).containsEntry("requestState", "opaque-state")
                .containsEntry("name", "summarise").containsEntry("arguments", Map.of("doc", "d1"));
        assertThat(server.bodies.get(1).get("inputResponses")).isEqualTo(Map.of("s1", executor.answer.result()));
        // The caller's own body is put back for the filters outside this one.
        assertThat(request.getBody()).isSameAs(callerBody);
        // The provenance rule (530) marks the session with this server as the source.
        assertThat(request.isSamplingAnswered()).isTrue();

        // The model is the workspace's, never the server's hint; the system prompt goes first; tagged as server-asked.
        McpSamplingExecutor.Call made = executor.calls.getFirst();
        assertThat(made.model()).isEqualTo("ws-model");
        assertThat(made.maxTokens()).isEqualTo(100);
        assertThat(made.messages()).containsExactly(Map.of("role", "system", "content", "Be brief."),
                Map.of("role", "user", "content", PROMPT));
        assertThat(made.metadata()).containsEntry("dvara_origin", "mcp_sampling")
                .containsEntry("mcp_server_id", "stub-a").containsEntry("mcp_tool_name", "summarise");

        AuditEvent asked = event("MCP_INPUT_REQUESTED");
        assertThat(asked.payload()).containsEntry("outcome", "fulfilled").containsEntry("responder", "gateway")
                .containsEntry("round", 1).containsEntry("trace_id", "trace-1");
        assertThat(firstRequest(asked)).containsEntry("decision", "fulfilled");
        AuditEvent modelCall = event("MCP_SAMPLING_CALL");
        assertThat(modelCall.payload()).containsEntry("outcome", "completed").containsEntry("llm_status", 200)
                .containsEntry("model_requested", "ws-model").containsEntry("model", "gpt-4o-mini-2024")
                .containsEntry("model_hints", List.of("claude-3-sonnet")).containsEntry("tokens_total", 42)
                .containsEntry("trace_id", "trace-1");
        assertThat(event("MCP_INPUT_RESPONDED").payload()).containsEntry("outcome", "forwarded")
                .containsEntry("responder", "gateway").containsEntry("input_response_keys", List.of("s1"));
        assertThat(String.valueOf(events())).doesNotContain(PROMPT).doesNotContain("opaque-state")
                .doesNotContain("dvara_live_key");
    }

    @Test
    void aMaxTokensAboveTheFleetBoundIsLowered_neverRaised() {
        properties.getSampling().setMaxTokens(64);
        StubServer server = new StubServer(n -> n == 1
                ? inputRequired(Map.of("s1", sampling(Map.of("maxTokens", 100_000))), null) : finalResult());

        filter.filter(call(), server);

        assertThat(executor.calls.getFirst().maxTokens()).isEqualTo(64);
        assertThat(server.bodies.get(1)).doesNotContainKey("requestState");
    }

    // --- refused before any model call ----------------------------------------------------------

    static Stream<Arguments> refusedRequests() {
        return Stream.of(
                Arguments.of("tools", Map.of("tools", List.of(Map.of("name", "get_weather"))), "tools_not_permitted"),
                Arguments.of("toolChoice", Map.of("toolChoice", Map.of("mode", "auto")), "tools_not_permitted"),
                Arguments.of("thisServer", Map.of("includeContext", "thisServer"), "include_context_refused"),
                Arguments.of("allServers", Map.of("includeContext", "allServers"), "include_context_refused"),
                Arguments.of("image", Map.of("messages", List.of(Map.of("role", "user", "content",
                        Map.of("type", "image", "data", "AAAA", "mimeType", "image/png")))), "content_not_supported"),
                Arguments.of("no maxTokens", Map.of("maxTokens", "lots"), "max_tokens_invalid"),
                Arguments.of("zero maxTokens", Map.of("maxTokens", 0), "max_tokens_invalid"),
                Arguments.of("system role", Map.of("messages", List.of(Map.of("role", "system", "content",
                        Map.of("type", "text", "text", "x")))), "request_invalid"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedRequests")
    void aRequestThatWouldEscalateIsRefusedBeforeAnyModelCall(String name, Map<String, Object> extra,
                                                              String reason) {
        StubServer server = new StubServer(n -> inputRequired(Map.of("s1", sampling(extra)), null));

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(executor.calls).isEmpty();
        assertThat(server.bodies).hasSize(1);
        AuditEvent asked = event("MCP_INPUT_REQUESTED");
        assertThat(asked.payload()).containsEntry("outcome", "refused").containsEntry("error_code",
                "MCP_SAMPLING_REFUSED");
        assertThat(firstRequest(asked)).containsEntry("decision", "refused").containsEntry("reason", reason);
    }

    @Test
    void aWorkspacePolicyThatDeniesSampling_refusesWithNoModelCall() {
        when(policy.evaluate(any(), any())).thenReturn(PolicyDecision.deny("no model calls from tools"));

        McpResponse response = filter.filter(call(),
                new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).isEmpty();
        assertThat(firstRequest(event("MCP_INPUT_REQUESTED"))).containsEntry("reason", "policy_denied");
        verify(policy).evaluate(any(), org.mockito.ArgumentMatchers.argThat(r ->
                "input_requests/sampling".equals(r.getMetadata().get("mcp.operation"))));
    }

    @Test
    void withoutASamplingModel_itIsRefused() {
        settings(Map.of("mcp.input_requests.sampling", "gateway"));

        McpResponse response = filter.filter(call(),
                new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).isEmpty();
        assertThat(firstRequest(event("MCP_INPUT_REQUESTED"))).containsEntry("reason", "no_model");
    }

    @Test
    void anOAuthCaller_hasNoKeyToMakeTheCallWith_andIsRefused() {
        McpRequest request = call();
        request.setAuthMethod("oauth");
        request.setApiKey("eyJhbGciOi.token.sig");

        McpResponse response = filter.filter(request,
                new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).isEmpty();
        assertThat(firstRequest(event("MCP_INPUT_REQUESTED"))).containsEntry("reason", "no_api_key");
    }

    @Test
    void samplingBesideAnElicitation_isRefusedNotSplit() {
        Map<String, Object> elicitation = Map.of("method", "elicitation/create", "params", Map.of("message", "Who?"));

        McpResponse response = filter.filter(call(), new StubServer(n -> inputRequired(
                new LinkedHashMap<>(Map.of("s1", sampling(Map.of()), "e1", elicitation)), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).isEmpty();
        assertThat(String.valueOf(event("MCP_INPUT_REQUESTED").payload())).contains("mixed_input_requests");
    }

    /**
     * A resource read and a prompt get the same sampling as a tool call. The retry is the caller's own read or
     * prompt with the answer and the server's state added, under the same bounds and records.
     */
    @ParameterizedTest
    @MethodSource("readAndPrompt")
    void onAResourceReadOrAPrompt_theGatewayAnswersSamplingAsOnAToolCall(String operation, Map<String, Object> body) {
        StubServer server = new StubServer(n -> n == 1
                ? inputRequired(Map.of("s1", sampling(Map.of())), "opaque-state") : finalResult());
        McpRequest request = McpRequest.builder().workspaceId("ws-a").serverId("stub-a").operation(operation)
                .traceId("trace-1").apiKey("dvara_live_key").authMethod("api_key")
                .body(new LinkedHashMap<>(body)).build();

        McpResponse response = filter.filter(request, server);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(String.valueOf(response.getBody())).contains("Summary: Paris.");
        assertThat(server.samplingDeclared).containsExactly(true, true);
        assertThat(server.bodies.get(1)).containsAllEntriesOf(body).containsEntry("requestState", "opaque-state")
                .containsEntry("inputResponses", Map.of("s1", executor.answer.result()));
        assertThat(executor.calls).singleElement().satisfies(c -> assertThat(c.metadata())
                .containsEntry("mcp_operation", operation).doesNotContainKey("mcp_tool_name"));
        assertThat(event("MCP_INPUT_REQUESTED").payload()).containsEntry("operation", operation)
                .containsEntry("outcome", "fulfilled");
        assertThat(event("MCP_INPUT_RESPONDED").payload()).containsEntry("operation", operation);
    }

    /** The round bound holds on a read as on a tool call, and the refusal names the read. */
    @Test
    void onAResourceRead_aServerThatKeepsAsking_isStoppedAtTheRoundBound() {
        StubServer server = new StubServer(n -> inputRequired(Map.of("s" + n, sampling(Map.of())), "st-" + n));

        McpResponse response = filter.filter(McpRequest.builder().workspaceId("ws-a").serverId("stub-a")
                .operation("resources/read").apiKey("k").authMethod("api_key")
                .body(new LinkedHashMap<>(Map.of("uri", "file:///a"))).build(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(response.getErrorMessage()).contains("for one resource read")
                .endsWith("The resource read was not completed.");
        assertThat(executor.calls).hasSize(3);
        assertThat(server.bodies).hasSize(4);
    }

    static Stream<Arguments> readAndPrompt() {
        return Stream.of(Arguments.of("resources/read", Map.of("uri", "file:///notes.md")),
                Arguments.of("prompts/get", Map.of("name", "brief", "arguments", Map.of("topic", "release"))));
    }

    // --- a task waiting for input ----------------------------------------------------------

    private static McpRequest taskPoll() {
        return McpRequest.builder().workspaceId("ws-a").serverId("stub-a").operation("tasks/get")
                .taskHandle("dvt_sealed").taskRef("t-ref-1").taskToolName("summarise").taskOwner("key:key-1")
                .traceId("trace-1").sessionId("sess-1").apiKey("dvara_live_key").apiKeyId("key-1")
                .authMethod("api_key").inputRequestsRelayable(true)
                .body(new LinkedHashMap<>(Map.of("taskId", "upstream-task-9"))).build();
    }

    private static McpResponse taskWaiting(Map<String, Object> requests) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("taskId", "upstream-task-9");
        body.put("status", "input_required");
        body.put("inputRequests", requests);
        return McpResponse.builder().httpStatus(200).body(body).build();
    }

    private static McpResponse taskWorking() {
        return McpResponse.builder().httpStatus(200)
                .body(Map.of("taskId", "upstream-task-9", "status", "working")).build();
    }

    /**
     * A task polled while it waits for a sampling answer gets it from the gateway, as a tool call does. The
     * answer goes back to that task with tasks/update, the task is read again, and the caller sees the task moving on.
     */
    @Test
    void onATaskWaitingForInput_theGatewayAnswersSampling_withTasksUpdateToThatTask() {
        StubServer server = new StubServer(n -> switch (n) {
            case 1 -> taskWaiting(Map.of("s1", sampling(Map.of())));
            case 2 -> McpResponse.builder().httpStatus(200).body(Map.of()).build();
            default -> taskWorking();
        });
        McpRequest request = taskPoll();
        Map<String, Object> pollBody = request.getBody();

        McpResponse response = filter.filter(request, server);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("status", "working");
        assertThat(server.operations).containsExactly("tasks/get", "tasks/update", "tasks/get");
        assertThat(server.samplingDeclared).containsExactly(true, true, true);
        assertThat(server.bodies.get(1)).isEqualTo(Map.of("taskId", "upstream-task-9",
                "inputResponses", Map.of("s1", executor.answer.result())));
        assertThat(server.bodies.get(2)).isEqualTo(Map.of("taskId", "upstream-task-9"));
        // The request is the caller's poll again for the filters outside this one.
        assertThat(request.getOperation()).isEqualTo("tasks/get");
        assertThat(request.getBody()).isSameAs(pollBody);

        assertThat(executor.calls).singleElement().satisfies(c -> assertThat(c.metadata())
                .containsEntry("mcp_operation", "tasks/get").containsEntry("mcp_task_ref", "t-ref-1")
                .containsEntry("mcp_tool_name", "summarise"));
        assertThat(event("MCP_INPUT_REQUESTED").payload()).containsEntry("outcome", "fulfilled")
                .containsEntry("task_ref", "t-ref-1");
        assertThat(event("MCP_SAMPLING_CALL").payload()).containsEntry("task_ref", "t-ref-1");
        assertThat(event("MCP_INPUT_RESPONDED").payload()).containsEntry("sent_with", "tasks/update")
                .containsEntry("input_response_keys", List.of("s1")).containsEntry("operation", "tasks/get");
    }

    /** A server that refuses the task update ends the poll with its refusal; the task is not read again. */
    @Test
    void aTaskUpdateTheServerRefuses_endsThePoll() {
        StubServer server = new StubServer(n -> n == 1 ? taskWaiting(Map.of("s1", sampling(Map.of())))
                : McpResponse.builder().httpStatus(404).errorCode("MCP_TASK_NOT_FOUND").errorMessage("gone").build());

        McpResponse response = filter.filter(taskPoll(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_TASK_NOT_FOUND");
        assertThat(server.operations).containsExactly("tasks/get", "tasks/update");
        assertThat(executor.calls).hasSize(1);
    }

    /** The same checks before any model call hold on a task: tool use is refused, nothing is sent back. */
    @Test
    void onATask_aRequestThatWouldEscalate_isRefusedBeforeAnyModelCall() {
        StubServer server = new StubServer(n -> taskWaiting(Map.of("s1", sampling(Map.of("tools", List.of())))));

        McpResponse response = filter.filter(taskPoll(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(response.getErrorMessage()).endsWith("The task poll was not completed.");
        assertThat(executor.calls).isEmpty();
        assertThat(server.operations).containsExactly("tasks/get");
    }

    /** A task in a workspace that did not opt in keeps the refusal, and sampling is not declared. */
    @Test
    void onATask_withoutTheSetting_samplingIsRefused() {
        settings(Map.of());
        StubServer server = new StubServer(n -> taskWaiting(Map.of("s1", sampling(Map.of()))));

        McpResponse response = filter.filter(taskPoll(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(server.samplingDeclared).containsExactly(false);
        assertThat(executor.calls).isEmpty();
        assertThat(firstRequest(event("MCP_INPUT_REQUESTED"))).containsEntry("reason", "sampling_refused");
    }

    @Test
    void onAnOperationOtherThanTheThreeMrtrRequests_itIsRefused_andNotDeclared() {
        StubServer server = new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), null));

        McpResponse response = filter.filter(call("completion/complete"), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(server.samplingDeclared).containsExactly(false);
        assertThat(executor.calls).isEmpty();
        assertThat(firstRequest(event("MCP_INPUT_REQUESTED"))).containsEntry("reason", "operation_not_supported");
    }

    // --- bounded -----------------------------------------------------------------------------------

    @Test
    void aServerThatKeepsAsking_isStoppedAtTheRoundBound() {
        StubServer server = new StubServer(n -> inputRequired(Map.of("s" + n, sampling(Map.of())), "st-" + n));

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).hasSize(3);
        assertThat(server.bodies).hasSize(4);
        assertThat(events().stream().filter(e -> e.eventType().equals("MCP_INPUT_REQUESTED"))
                .map(e -> e.payload().get("outcome")).toList())
                .containsExactly("fulfilled", "fulfilled", "fulfilled", "refused");
        assertThat(String.valueOf(events().getLast().payload())).contains("limit_reached");
    }

    @Test
    void moreModelCallsThanTheBoundInOneResult_areRefusedBeforeAnyIsMade() {
        properties.getSampling().setMaxModelCalls(2);
        Map<String, Object> three = new LinkedHashMap<>();
        for (int i = 1; i <= 3; i++) {
            three.put("s" + i, sampling(Map.of()));
        }

        McpResponse response = filter.filter(call(), new StubServer(n -> inputRequired(three, null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(executor.calls).isEmpty();
    }

    // --- the LLM plane says no ----------------------------------------------------------------------

    @Test
    void aModelCallTheLlmPlaneRefuses_endsTheToolCall_andNothingReachesTheServer() {
        executor.answer = McpSamplingExecutor.Outcome.failed(402, "budget_exceeded", "Monthly budget exhausted.");
        StubServer server = new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), "st"));

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_FAILED");
        assertThat(response.getHttpStatus()).isEqualTo(402);
        assertThat(String.valueOf(response.getBody())).contains("llm_error_code=budget_exceeded");
        assertThat(server.bodies).hasSize(1);
        assertThat(event("MCP_SAMPLING_CALL").payload()).containsEntry("outcome", "failed")
                .containsEntry("llm_status", 402).containsEntry("llm_error_code", "budget_exceeded");
        assertThat(event("MCP_INPUT_REQUESTED").payload()).containsEntry("error_code", "MCP_SAMPLING_FAILED");
    }

    @Test
    void anLlmPlaneThatCannotBeReached_isA502() {
        executor.answer = McpSamplingExecutor.Outcome.failed(0, "llm_plane_unavailable", "down");

        McpResponse response = filter.filter(call(),
                new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_FAILED");
        assertThat(response.getHttpStatus()).isEqualTo(502);
    }

    @Test
    void withoutAnExecutor_theWorkspaceSettingCannotTurnItOn() {
        filter = new McpInputRequestFilter(properties, workspaces, policy, audit);
        StubServer server = new StubServer(n -> inputRequired(Map.of("s1", sampling(Map.of())), null));

        McpResponse response = filter.filter(call(), server);

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(server.samplingDeclared).containsExactly(false);
    }
}
