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
import com.dvarahq.core.policy.PolicyContext;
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
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MCP 2026-07-28 lets a server answer a call with {@code resultType: "input_required"} and a map of input
 * requests. A sampling request among them is a tool server asking for a model call; relayed, that call would miss the
 * LLM plane (no policy, no PII scan, no budget, no audit). The failure mode is silent forwarding, so each rule is
 * asserted here: sampling is refused with a typed error, elicitation and roots follow the workspace, the opaque
 * {@code requestState} is bounded and never read, and every round trip is recorded.
 */
class McpInputRequestFilterTest {

    private static final String SAMPLING_TEXT = "What is the capital of France?";

    private AuditWriter audit;
    private WorkspaceRepository workspaces;
    private PolicyEngine policy;
    private McpInputRequestProperties properties;
    private McpInputRequestFilter filter;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(workspace(Map.of())));
        policy = mock(PolicyEngine.class);
        when(policy.evaluate(any(), any())).thenReturn(PolicyDecision.ALLOW);
        properties = new McpInputRequestProperties();
        filter = new McpInputRequestFilter(properties, workspaces, policy, audit);
    }

    private static Workspace workspace(Map<String, Object> metadata) {
        return Workspace.builder().id("ws-a").name("a").status(WorkspaceStatus.ACTIVE).metadata(metadata).build();
    }

    private static McpRequest call(boolean relayable, Map<String, Object> body) {
        return McpRequest.builder().workspaceId("ws-a").serverId("stub-a").operation("tools/call")
                .toolName("book_flight").traceId("trace-1").sessionId("sess-1").body(body)
                .inputRequestsRelayable(relayable).build();
    }

    private static McpRequest call(boolean relayable) {
        return call(relayable, Map.of("name", "book_flight", "arguments", Map.of()));
    }

    private static Map<String, Object> elicitation() {
        return Map.of("method", "elicitation/create", "params", Map.of("mode", "form",
                "message", "Please provide your GitHub username",
                "requestedSchema", Map.of("type", "object")));
    }

    private static Map<String, Object> sampling() {
        return Map.of("method", "sampling/createMessage", "params", Map.of(
                "messages", List.of(Map.of("role", "user", "content", Map.of("type", "text", "text", SAMPLING_TEXT))),
                "maxTokens", 100));
    }

    private static Map<String, Object> roots() {
        return Map.of("method", "roots/list", "params", Map.of());
    }

    private static McpResponse inputRequired(Map<String, Object> requests, Object requestState) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resultType", "input_required");
        if (requests != null) {
            body.put("inputRequests", requests);
        }
        if (requestState != null) {
            body.put("requestState", requestState);
        }
        return McpResponse.builder().httpStatus(200).body(body).latencyMs(5).responseBytes(100).build();
    }

    private static McpFilterChain answering(McpResponse response) {
        return req -> response;
    }

    private AuditEvent onlyEvent() {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(captor.capture());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> requestsIn(AuditEvent event) {
        return (List<Map<String, Object>>) event.payload().get("input_requests");
    }

    // --- sampling: never relayed ----------------------------------------------------------------

    @Test
    void aSamplingRequestIsRefusedWithATypedError_andNeverReachesTheCaller() {
        McpResponse response = filter.filter(call(true),
                answering(inputRequired(Map.of("capital_of_france", sampling()), "state-1")));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(String.valueOf(response.getBody())).doesNotContain(SAMPLING_TEXT).doesNotContain("state-1");

        AuditEvent event = onlyEvent();
        assertThat(event.eventType()).isEqualTo("MCP_INPUT_REQUESTED");
        assertThat(event.workspaceId()).isEqualTo("ws-a");
        assertThat(event.payload()).containsEntry("outcome", "refused")
                .containsEntry("error_code", "MCP_SAMPLING_REFUSED")
                .containsEntry("server_id", "stub-a").containsEntry("tool_name", "book_flight")
                .containsEntry("trace_id", "trace-1").containsEntry("session_id", "sess-1");
        assertThat(requestsIn(event)).singleElement().satisfies(r -> assertThat(r)
                .containsEntry("key", "capital_of_france").containsEntry("method", "sampling/createMessage")
                .containsEntry("decision", "refused").containsEntry("reason", "sampling_refused"));
        assertThat(String.valueOf(event.payload())).doesNotContain(SAMPLING_TEXT);
    }

    /** A sampling request refuses the whole result, even beside a request that would be allowed. */
    @Test
    void aSamplingRequestBesideAnAllowedOneRefusesTheWholeResult() {
        McpResponse response = filter.filter(call(true), answering(inputRequired(
                Map.of("github_login", elicitation(), "capital_of_france", sampling()), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(String.valueOf(response.getBody())).doesNotContain("GitHub username");
    }

    /** No setting, workspace value or policy relays sampling. */
    @Test
    void noWorkspaceSettingRelaysSampling() {
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(workspace(Map.of(
                "mcp.input_requests.sampling", "allow"))));

        McpResponse response = filter.filter(call(true),
                answering(inputRequired(Map.of("s", sampling()), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
    }

    // --- elicitation ------------------------------------------------------------------------------

    @Test
    void anElicitationIsRelayedByDefault_andRecorded() {
        McpResponse upstream = inputRequired(Map.of("github_login", elicitation()), "state-1");

        McpResponse response = filter.filter(call(true), answering(upstream));

        assertThat(response).isSameAs(upstream);
        AuditEvent event = onlyEvent();
        assertThat(event.payload()).containsEntry("outcome", "relayed")
                .containsEntry("request_state_bytes", 7);
        assertThat(event.payload().get("request_state_sha256")).asString().hasSize(64);
        assertThat(String.valueOf(event.payload())).doesNotContain("state-1");
        assertThat(requestsIn(event)).singleElement().satisfies(r -> assertThat(r)
                .containsEntry("method", "elicitation/create").containsEntry("decision", "relayed"));
    }

    @Test
    void aWorkspaceCanRefuseElicitation() {
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(workspace(Map.of(
                "mcp.input_requests.elicitation", "refuse"))));

        McpResponse response = filter.filter(call(true),
                answering(inputRequired(Map.of("github_login", elicitation()), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_INPUT_REQUEST_REFUSED");
        assertThat(requestsIn(onlyEvent())).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("reason", "workspace_setting"));
    }

    // --- a task's input requests ---------------------------------------------------------

    private static McpRequest poll() {
        return McpRequest.builder().workspaceId("ws-a").serverId("stub-a").operation("tasks/get")
                .traceId("trace-1").body(Map.of("taskId", "up-1")).inputRequestsRelayable(true).build();
    }

    private static McpResponse taskWaitingFor(Map<String, Object> requests) {
        return McpResponse.builder().httpStatus(200).body(Map.of("resultType", "complete", "taskId", "up-1",
                "status", "input_required", "inputRequests", requests)).build();
    }

    /** A task waiting for input carries the server's input requests, which are decided as an MRTR result's are. */
    @Test
    void aPolledTasksInputRequestsAreDecidedAndRecorded() {
        McpResponse upstream = taskWaitingFor(Map.of("confirm", elicitation()));

        assertThat(filter.filter(poll(), answering(upstream))).isSameAs(upstream);
        AuditEvent event = onlyEvent();
        assertThat(event.eventType()).isEqualTo("MCP_INPUT_REQUESTED");
        assertThat(event.payload()).containsEntry("operation", "tasks/get").containsEntry("outcome", "relayed");
    }

    @Test
    void aPolledTasksSamplingRequestIsRefused() {
        McpResponse response = filter.filter(poll(), answering(taskWaitingFor(Map.of("ask", sampling()))));

        assertThat(response.getErrorCode()).isEqualTo("MCP_SAMPLING_REFUSED");
        assertThat(String.valueOf(response.getBody())).doesNotContain(SAMPLING_TEXT);
    }

    /** tasks/update carries the answers; they are recorded by key, as an MRTR retry's are. */
    @Test
    void aTaskUpdatesAnswersAreRecordedByKey() {
        McpRequest update = McpRequest.builder().workspaceId("ws-a").serverId("stub-a").operation("tasks/update")
                .body(Map.of("taskId", "up-1", "inputResponses", Map.of("confirm", Map.of("action", "accept"))))
                .inputRequestsRelayable(true).build();

        filter.filter(update, answering(McpResponse.builder().httpStatus(200)
                .body(Map.of("resultType", "complete")).build()));

        AuditEvent event = onlyEvent();
        assertThat(event.eventType()).isEqualTo("MCP_INPUT_RESPONDED");
        assertThat(event.payload()).containsEntry("input_response_keys", List.of("confirm"))
                .containsEntry("outcome", "forwarded");
    }

    // --- roots ------------------------------------------------------------------------------------

    @Test
    void aRootsRequestIsRefusedByDefault() {
        McpResponse response = filter.filter(call(true), answering(inputRequired(Map.of("r", roots()), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_INPUT_REQUEST_REFUSED");
        assertThat(requestsIn(onlyEvent())).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("method", "roots/list").containsEntry("reason", "fleet_default"));
    }

    @Test
    void aWorkspaceCanAllowRoots() {
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(workspace(Map.of(
                "mcp.input_requests.roots", "allow"))));
        McpResponse upstream = inputRequired(Map.of("r", roots()), null);

        assertThat(filter.filter(call(true), answering(upstream))).isSameAs(upstream);
    }

    /** A workspace policy can deny a type the settings allow; it sees operation input_requests/{type}. */
    @Test
    void aWorkspacePolicyCanDenyAnAllowedType() {
        when(policy.evaluate(argThat((PolicyContext c) -> c != null && c.attributes() != null
                && "input_requests/elicitation".equals(c.attributes().get("mcp.operation"))), any()))
                .thenReturn(PolicyDecision.deny("no prompts to users", "pol-1", "no-elicit"));

        McpResponse response = filter.filter(call(true),
                answering(inputRequired(Map.of("github_login", elicitation()), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_INPUT_REQUEST_REFUSED");
        assertThat(requestsIn(onlyEvent())).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("reason", "policy_denied"));
    }

    @Test
    void anUnknownInputRequestIsRefused() {
        McpResponse response = filter.filter(call(true), answering(inputRequired(
                Map.of("x", Map.of("method", "tools/call", "params", Map.of())), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_INPUT_REQUEST_REFUSED");
        assertThat(requestsIn(onlyEvent())).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("reason", "unknown_type"));
    }

    /** A hostile server cannot fill the audit record: past 32 requests the result is refused and the rest unrecorded. */
    @Test
    void tooManyInputRequestsAreRefused() {
        Map<String, Object> many = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) {
            many.put("k" + i, elicitation());
        }

        McpResponse response = filter.filter(call(true), answering(inputRequired(many, null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_INPUT_REQUEST_REFUSED");
        AuditEvent event = onlyEvent();
        assertThat(requestsIn(event)).hasSize(32);
        assertThat(event.payload()).containsEntry("input_request_count", 40);
    }

    // --- a surface that cannot carry a round trip -------------------------------------------------

    /** The native endpoint speaks 2025-06-18, which has no round trips: nothing is relayed there. */
    @Test
    void whereTheSurfaceCannotCarryARoundTrip_evenAnAllowedRequestIsRefused() {
        McpResponse response = filter.filter(call(false),
                answering(inputRequired(Map.of("github_login", elicitation()), null)));

        assertThat(response.getErrorCode()).isEqualTo("MCP_INPUT_REQUIRED_UNSUPPORTED");
        assertThat(onlyEvent().payload()).containsEntry("outcome", "refused");
    }

    // --- requestState: opaque and bounded ---------------------------------------------------------

    @Test
    void anOversizeRequestStateFromTheServerIsRefused() {
        properties.setMaxRequestStateBytes(8);

        McpResponse response = filter.filter(call(true),
                answering(inputRequired(Map.of("github_login", elicitation()), "123456789")));

        assertThat(response.getErrorCode()).isEqualTo("MCP_REQUEST_STATE_INVALID");
        assertThat(onlyEvent().payload()).containsEntry("request_state_bytes", 9);
    }

    @Test
    void aRequestStateThatIsNotAStringIsRefused() {
        McpResponse response = filter.filter(call(true),
                answering(inputRequired(Map.of("github_login", elicitation()), Map.of("user", "admin"))));

        assertThat(response.getErrorCode()).isEqualTo("MCP_REQUEST_STATE_INVALID");
    }

    /** The retry: an oversize requestState from the client never reaches the server. */
    @Test
    void anOversizeRequestStateOnTheRetryIsRefusedBeforeTheServer() {
        properties.setMaxRequestStateBytes(8);
        AtomicInteger reached = new AtomicInteger();

        McpResponse response = filter.filter(call(true, Map.of("name", "book_flight", "arguments", Map.of(),
                "inputResponses", Map.of("github_login", Map.of("action", "accept")),
                "requestState", "123456789")), req -> {
            reached.incrementAndGet();
            return McpResponse.builder().httpStatus(200).body(Map.of("content", List.of())).build();
        });

        assertThat(reached).hasValue(0);
        assertThat(response.getHttpStatus()).isEqualTo(400);
        assertThat(response.getErrorCode()).isEqualTo("MCP_REQUEST_STATE_INVALID");
    }

    /** The retry is recorded with the same state digest, so the round trips of one logical call can be joined. */
    @Test
    void theRetryIsRecordedWithTheStateDigest_soItJoinsTheFirstRoundTrip() {
        filter.filter(call(true), answering(inputRequired(Map.of("github_login", elicitation()), "state-1")));
        filter.filter(call(true, Map.of("name", "book_flight", "arguments", Map.of(),
                        "inputResponses", Map.of("github_login", Map.of("action", "accept")),
                        "requestState", "state-1")),
                answering(McpResponse.builder().httpStatus(200).body(Map.of("content", List.of())).build()));

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, org.mockito.Mockito.times(2)).write(captor.capture());
        AuditEvent first = captor.getAllValues().get(0);
        AuditEvent retry = captor.getAllValues().get(1);
        assertThat(retry.eventType()).isEqualTo("MCP_INPUT_RESPONDED");
        assertThat(retry.payload()).containsEntry("input_response_keys", List.of("github_login"))
                .containsEntry("request_state_sha256", first.payload().get("request_state_sha256"));
    }

    /** A retry on a surface that cannot carry a round trip is refused: the gateway never relayed the requests. */
    @Test
    void aRetryWhereTheSurfaceCannotCarryARoundTripIsRefused() {
        AtomicInteger reached = new AtomicInteger();

        McpResponse response = filter.filter(call(false, Map.of("name", "book_flight",
                "inputResponses", Map.of("k", Map.of()))), req -> {
            reached.incrementAndGet();
            return null;
        });

        assertThat(reached).hasValue(0);
        assertThat(response.getErrorCode()).isEqualTo("MCP_INPUT_REQUIRED_UNSUPPORTED");
    }

    // --- ordinary traffic -------------------------------------------------------------------------

    @Test
    void anOrdinaryResultIsUntouched_andNothingIsRecorded() {
        McpResponse upstream = McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "ok")))).build();

        assertThat(filter.filter(call(true), answering(upstream))).isSameAs(upstream);
        verify(audit, never()).write(any());
    }

    @Test
    void itSitsJustInsideRouting_soItSeesTheServersAnswerBeforeAnyOtherFilter() {
        assertThat(filter.order()).isGreaterThan(790).isLessThan(800);
    }
}
