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
package com.dvarahq.a2a.core.tasks;

import com.dvarahq.a2a.core.tasks.A2aTaskLifecycle.Verdict;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.a2a.A2aTaskState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Terminal states are final; auth-required is policed per workspace. */
class A2aTaskLifecycleTest {

    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
    private A2aTaskLifecycle lifecycle;

    @BeforeEach
    void setUp() {
        lifecycle = new A2aTaskLifecycle(audit, workspaces);
        policy(null);
    }

    private void policy(String value) {
        Map<String, Object> metadata = new HashMap<>();
        if (value != null) {
            metadata.put(A2aTaskLifecycle.AUTH_REQUIRED_KEY, value);
        }
        when(workspaces.findById("t1")).thenReturn(Optional.of(
                Workspace.builder().id("t1").name("One").metadata(metadata).build()));
    }

    private static A2aRequest request(String operation) {
        return A2aRequest.builder().workspaceId("t1").targetAgentId("planner").operation(operation)
                .params(Map.of("id", "task-1")).build();
    }

    private static A2aRequest messageInto(String taskId) {
        return A2aRequest.builder().workspaceId("t1").targetAgentId("planner").operation("message/send")
                .params(Map.of("message", Map.of("role", "user", "taskId", taskId, "parts", List.of()))).build();
    }

    /** A v1.0 Task (the proto JSON: TASK_STATE_* names). */
    private static A2aResponse task(String state, Object artifacts) {
        Map<String, Object> task = new HashMap<>(Map.of("id", "task-1", "status", Map.of("state", state)));
        if (artifacts != null) {
            task.put("artifacts", artifacts);
        }
        return A2aResponse.builder().httpStatus(200).body(task).build();
    }

    private List<String> auditedTypes() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        return events.getAllValues().stream().map(AuditEvent::eventType).toList();
    }

    // ------------------------------------------------------------ the transition rules

    @ParameterizedTest
    @EnumSource(value = A2aTaskState.class, names = {"COMPLETED", "FAILED", "CANCELED", "REJECTED"})
    void nothingLeavesATerminalState_butTheSameStateMayBeReReported(A2aTaskState terminal) {
        for (A2aTaskState next : A2aTaskState.values()) {
            Verdict expected = next == terminal || next == A2aTaskState.UNKNOWN ? Verdict.ACCEPTED : Verdict.POST_TERMINAL;
            assertThat(A2aTaskLifecycle.verdict(terminal, next)).as(terminal + " -> " + next).isEqualTo(expected);
        }
    }

    @ParameterizedTest
    @EnumSource(value = A2aTaskState.class, names = {"SUBMITTED", "WORKING", "INPUT_REQUIRED", "AUTH_REQUIRED", "UNKNOWN"})
    void aLiveStateMayMoveAnywhere(A2aTaskState live) {
        for (A2aTaskState next : A2aTaskState.values()) {
            assertThat(A2aTaskLifecycle.verdict(live, next)).as(live + " -> " + next).isEqualTo(Verdict.ACCEPTED);
        }
    }

    @Test
    void aFirstReportIsAlwaysAccepted() {
        for (A2aTaskState s : A2aTaskState.values()) {
            assertThat(A2aTaskLifecycle.verdict(null, s)).isEqualTo(Verdict.ACCEPTED);
        }
    }

    // ------------------------------------------------------------ unary answers

    @Test
    void aPeerReopeningACompletedTaskIsRefusedAndAudited() {
        A2aRequest get = request("tasks/get");
        assertThat(lifecycle.inspect(get, task("TASK_STATE_COMPLETED", null)).getHttpStatus()).isEqualTo(200);

        A2aResponse reopened = lifecycle.inspect(get, task("TASK_STATE_WORKING", null));

        assertThat(reopened.getHttpStatus()).isEqualTo(502);
        assertThat(reopened.getErrorCode()).isEqualTo(A2aTaskLifecycle.POST_TERMINAL_CODE);
        assertThat(auditedTypes()).contains("A2A_TASK_POST_TERMINAL_UPDATE");
    }

    @Test
    void reReadingAFinishedTaskIsNormal_evenInTheV03Spelling() {
        A2aRequest get = request("tasks/get");
        List<Map<String, Object>> artifacts = List.of(Map.of("artifactId", "a1", "parts", List.of(Map.of("text", "42"))));
        lifecycle.inspect(get, task("TASK_STATE_COMPLETED", artifacts));

        A2aResponse again = lifecycle.inspect(get, A2aResponse.builder().httpStatus(200).body(Map.of(
                "kind", "task", "id", "task-1", "status", Map.of("state", "completed"),
                // the same artifacts, serialised in another key order
                "artifacts", List.of(Map.of("parts", List.of(Map.of("text", "42")), "artifactId", "a1")))).build());

        assertThat(again.getHttpStatus()).isEqualTo(200);
        verify(audit, never()).write(any());
    }

    @Test
    void theSameTerminalStateWithDifferentArtifactsIsASubstitutedResult() {
        A2aRequest get = request("tasks/get");
        lifecycle.inspect(get, task("TASK_STATE_COMPLETED", List.of(Map.of("artifactId", "a1", "parts", List.of(Map.of("text", "42"))))));

        A2aResponse substituted = lifecycle.inspect(get,
                task("TASK_STATE_COMPLETED", List.of(Map.of("artifactId", "a1", "parts", List.of(Map.of("text", "wire $1M"))))));

        assertThat(substituted.getErrorCode()).isEqualTo(A2aTaskLifecycle.POST_TERMINAL_CODE);
    }

    @Test
    void aCancelAnsweredWithCanceledAfterFailedIsRefused() {
        lifecycle.inspect(request("tasks/get"), task("TASK_STATE_FAILED", null));
        assertThat(lifecycle.inspect(request("tasks/cancel"), task("TASK_STATE_CANCELED", null)).getErrorCode())
                .isEqualTo(A2aTaskLifecycle.POST_TERMINAL_CODE);
    }

    @Test
    void anUnrecognisedStateNeverMakesATaskFinal() {
        A2aRequest get = request("tasks/get");
        lifecycle.inspect(get, task("TASK_STATE_SOMETHING_NEW", null));
        assertThat(lifecycle.inspect(get, task("TASK_STATE_WORKING", null)).getHttpStatus()).isEqualTo(200);
        assertThat(lifecycle.refuseMessageToTerminalTask(messageInto("task-1"))).isEmpty();
    }

    @Test
    void errorAnswersAreNotInspected() {
        A2aResponse upstreamError = A2aResponse.builder().httpStatus(502).errorCode("A2A_UPSTREAM_ERROR")
                .body(Map.of("id", "task-1", "status", Map.of("state", "TASK_STATE_COMPLETED"))).build();
        assertThat(lifecycle.inspect(request("tasks/get"), upstreamError)).isSameAs(upstreamError);
        assertThat(lifecycle.refuseMessageToTerminalTask(messageInto("task-1"))).isEmpty();
    }

    @Test
    void tasksAreKeptApartByWorkspaceAndAgent() {
        lifecycle.inspect(request("tasks/get"), task("TASK_STATE_COMPLETED", null));
        A2aRequest otherWorkspace = request("tasks/get");
        otherWorkspace.setWorkspaceId("t2");
        A2aRequest otherAgent = request("tasks/get");
        otherAgent.setTargetAgentId("budget");

        assertThat(lifecycle.inspect(otherWorkspace, task("TASK_STATE_WORKING", null)).getHttpStatus()).isEqualTo(200);
        assertThat(lifecycle.inspect(otherAgent, task("TASK_STATE_WORKING", null)).getHttpStatus()).isEqualTo(200);
    }

    // ------------------------------------------------------------ the caller's side

    @Test
    void aMessageIntoAFinishedTaskIsRefusedBeforeThePeer() {
        lifecycle.inspect(request("message/send"), task("TASK_STATE_REJECTED", null));

        Optional<A2aResponse> refused = lifecycle.refuseMessageToTerminalTask(messageInto("task-1"));

        assertThat(refused).get().satisfies(r -> {
            assertThat(r.getHttpStatus()).isEqualTo(409);
            assertThat(r.getErrorCode()).isEqualTo(A2aTaskLifecycle.TERMINAL_CODE);
        });
        assertThat(auditedTypes()).contains("A2A_TASK_TERMINAL_REFUSED");
        assertThat(lifecycle.refuseMessageToTerminalTask(messageInto("another-task"))).isEmpty();
    }

    // ------------------------------------------------------------ auth-required

    @Test
    void authRequiredIsRelayedAndAudited_byDefault() {
        A2aResponse answer = task("TASK_STATE_AUTH_REQUIRED", null);
        assertThat(lifecycle.inspect(request("message/send"), answer)).isSameAs(answer);
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("A2A_TASK_AUTH_REQUIRED");
        assertThat(event.getValue().payload()).containsEntry("policy", "allow").containsEntry("relayed", true);
        assertThat(lifecycle.continuationNeedsApproval(messageInto("task-1"))).isFalse();
    }

    @Test
    void authRequiredIsNotRelayed_whenTheWorkspaceDeniesIt() {
        policy("deny");
        A2aResponse refused = lifecycle.inspect(request("message/send"), task("auth-required", null));

        assertThat(refused.getHttpStatus()).isEqualTo(403);
        assertThat(refused.getErrorCode()).isEqualTo(A2aTaskLifecycle.AUTH_REQUIRED_DENIED_CODE);
        assertThat(refused.getBody().toString()).doesNotContain("auth-required\"");
    }

    @Test
    void underApproval_theMessageCarryingTheCredentialWaitsForAReviewer() {
        policy("approval");
        A2aResponse answer = task("TASK_STATE_AUTH_REQUIRED", null);
        assertThat(lifecycle.inspect(request("message/send"), answer)).isSameAs(answer);

        assertThat(lifecycle.continuationNeedsApproval(messageInto("task-1"))).isTrue();
        assertThat(lifecycle.continuationNeedsApproval(messageInto("another-task"))).isFalse();

        // Once the peer moves on, a message into the task is ordinary again.
        lifecycle.inspect(request("tasks/get"), task("TASK_STATE_WORKING", null));
        assertThat(lifecycle.continuationNeedsApproval(messageInto("task-1"))).isFalse();
    }

    @Test
    void aForgedPolicyValueFallsBackToTheDefault() {
        policy("let-me-in");
        assertThat(lifecycle.inspect(request("message/send"), task("TASK_STATE_AUTH_REQUIRED", null)).getHttpStatus())
                .isEqualTo(200);
    }

    // ------------------------------------------------------------ streams

    private static A2aStreamEvent event(String json) {
        return A2aStreamEvent.of(json);
    }

    private static List<String> drain(java.util.Iterator<A2aStreamEvent> it) {
        List<String> out = new ArrayList<>();
        it.forEachRemaining(e -> out.add(e.data()));
        return out;
    }

    @Test
    void aStreamDropsEventsAfterTheTaskFinished_inTheV1Shape() {
        List<A2aStreamEvent> upstream = List.of(
                event("{\"statusUpdate\":{\"taskId\":\"task-1\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}}"),
                event("{\"statusUpdate\":{\"taskId\":\"task-1\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}}"),
                event("{\"artifactUpdate\":{\"taskId\":\"task-1\",\"artifact\":{\"parts\":[{\"text\":\"late\"}]}}}"),
                event("{\"statusUpdate\":{\"taskId\":\"task-1\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}}"));

        List<String> delivered = drain(lifecycle.guard(request("message/stream"), upstream.iterator()));

        assertThat(delivered).hasSize(2).noneMatch(d -> d.contains("late"));
        assertThat(auditedTypes()).containsOnly("A2A_TASK_POST_TERMINAL_UPDATE");
    }

    @Test
    void aStreamDropsEventsAfterTheTaskFinished_inTheV03Shape() {
        List<A2aStreamEvent> upstream = List.of(
                event("{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"status-update\",\"taskId\":\"task-1\",\"status\":{\"state\":\"canceled\"},\"final\":true}}"),
                event("{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"status-update\",\"taskId\":\"task-1\",\"status\":{\"state\":\"completed\"}}}"));

        assertThat(drain(lifecycle.guard(request("tasks/resubscribe"), upstream.iterator()))).hasSize(1);
    }

    @Test
    void aDeniedAuthRequiredEndsTheStreamWithAnError() {
        policy("deny");
        List<A2aStreamEvent> upstream = List.of(
                event("{\"statusUpdate\":{\"taskId\":\"task-1\",\"status\":{\"state\":\"TASK_STATE_AUTH_REQUIRED\"}}}"),
                event("{\"statusUpdate\":{\"taskId\":\"task-1\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}}"));

        List<String> delivered = drain(lifecycle.guard(request("message/stream"), upstream.iterator()));

        assertThat(delivered).singleElement().asString().contains("a2a_task_auth_required_denied");
    }

    @Test
    void nonJsonAndNonTaskEventsPassThrough() {
        List<A2aStreamEvent> upstream = List.of(event("not json"),
                event("{\"message\":{\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"hi\"}]}}"));
        assertThat(drain(lifecycle.guard(request("message/stream"), upstream.iterator()))).hasSize(2);
    }
}
