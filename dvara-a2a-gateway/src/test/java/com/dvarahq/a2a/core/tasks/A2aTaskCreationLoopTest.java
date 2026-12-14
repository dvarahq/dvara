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

import com.dvarahq.a2a.core.A2aMethods.Method;
import com.dvarahq.a2a.core.A2aProtocolVersions;
import com.dvarahq.a2a.core.wire.A2aWire;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.a2a.A2aTaskCreationCheck;
import com.dvarahq.gateway.core.session.LoopRules;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A task the peer creates is judged for a creation loop: the same caller creating the same task again and
 * again, each time from a new session. Polls, resubscriptions and messages into a known task are not judged. With
 * the workspace's auto-kill on, the new task is cancelled at the peer and the session killed.
 */
class A2aTaskCreationLoopTest {

    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
    private final A2aSessionTracker tracker = mock(A2aSessionTracker.class);
    private final FakeCheck check = new FakeCheck();
    private final List<A2aRequest> sentToPeer = new ArrayList<>();
    private A2aTaskLifecycle lifecycle;

    /** The detector's rules over one in-memory history per workspace and caller, as the real check keeps them. */
    static final class FakeCheck implements A2aTaskCreationCheck {
        final List<String> judged = new ArrayList<>();
        final List<String> keys = new ArrayList<>();
        final Map<String, List<String>> histories = new HashMap<>();
        boolean autoKill;
        RuntimeException failure;

        @Override
        public Loop created(String workspaceId, String apiKeyId, String caller, String targetAgentId, String skill,
                            String hash) {
            if (failure != null) {
                throw failure;
            }
            keys.add(apiKeyId);
            judged.add(caller + " " + targetAgentId + " " + skill + " " + hash);
            List<String> history = histories.computeIfAbsent(workspaceId + "|" + caller, k -> new ArrayList<>());
            LoopRules.Verdict v = new LoopRules(5, 4, 3, Integer.MAX_VALUE, 100)
                    .appendAndEvaluate(history, targetAgentId + "::" + skill + ":" + hash, null, 1L);
            return v.loopDetected() ? new Loop(v.loopType(), "The same task was created 5 times running", autoKill)
                    : null;
        }
    }

    @BeforeEach
    void setUp() {
        when(workspaces.findById(anyString())).thenReturn(Optional.empty());
        lifecycle = new A2aTaskLifecycle(audit, workspaces);
        A2aFilter peer = (request, chain) -> {
            sentToPeer.add(request);
            return A2aResponse.builder().httpStatus(200).body(Map.of("jsonrpc", "2.0", "result",
                    Map.of("kind", "task", "id", request.getParams().get("id"),
                            "status", Map.of("state", "canceled")))).build();
        };
        lifecycle.setCreationCheck(check, tracker, () -> peer);
    }

    private static Map<String, Object> json(String text) {
        try {
            return JsonMapper.instance().readValue(text, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** A v0.3 {@code message/send} with no task, from a new session each time, as a retrying caller sends it. */
    private static A2aRequest send03(int i, String text) {
        return A2aRequest.builder().workspaceId("t1").apiKeyId("k1").targetAgentId("planner").skill("plan")
                .operation("message/send").sessionId("s-" + i).resolvedAgent(mock(A2aAgent.class))
                .params(json("""
                        {"message":{"messageId":"m-%d","role":"user","parts":[{"kind":"text","text":"%s"}]}}"""
                        .formatted(i, text))).build();
    }

    /** The same request from a v1.0 caller, read into the internal form as the controller reads it. */
    private static A2aRequest send10(int i, String text) {
        Map<String, Object> params = A2aWire.decodeParams(Method.SEND_MESSAGE, A2aProtocolVersions.V1_0, json("""
                {"message":{"messageId":"m-%d","role":"ROLE_USER","parts":[{"text":"%s"}]}}""".formatted(i, text)));
        A2aRequest request = send03(i, text);
        request.setParams(params);
        request.setProtocolVersion(A2aProtocolVersions.V1_0);
        return request;
    }

    /** A v0.3 answer: the new task. */
    private static A2aResponse task03(String id) {
        return A2aResponse.builder().httpStatus(200).body(json("""
                {"jsonrpc":"2.0","id":1,"result":{"kind":"task","id":"%s","contextId":"c-%s",
                 "status":{"state":"submitted"}}}""".formatted(id, id))).build();
    }

    /** A v1.0 answer: the new task, wrapped. */
    private static A2aResponse task10(String id) {
        return A2aResponse.builder().httpStatus(200).body(json("""
                {"task":{"id":"%s","contextId":"c-%s","status":{"state":"TASK_STATE_SUBMITTED"}}}"""
                .formatted(id, id))).build();
    }

    private List<AuditEvent> loopEvents() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeast(0)).write(events.capture());
        return events.getAllValues().stream().filter(e -> "A2A_LOOP_DETECTED".equals(e.eventType())).toList();
    }

    @Test
    void theSameTaskCreatedFromFiveSessionsIsRecordedAsALoop() {
        List<A2aResponse> answers = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            A2aResponse answer = task03("task-" + i);
            assertThat(lifecycle.inspect(send03(i, "plan Q4"), answer)).as("creation %d goes back as it is", i)
                    .isSameAs(answer);
            answers.add(answer);
        }

        assertThat(check.judged).hasSize(5).allMatch(j -> j.startsWith("key:k1 planner plan "));
        assertThat(check.keys).as("judged by the key's own settings").containsOnly("k1");
        assertThat(loopEvents()).singleElement().satisfies(e -> {
            assertThat(e.workspaceId()).isEqualTo("t1");
            assertThat(e.payload()).containsEntry("scope", "task_creation").containsEntry("task_id", "task-5")
                    .containsEntry("loop_type", "repetition").containsEntry("auto_kill", false)
                    .containsEntry("task_cancelled", false).containsEntry("session_killed", false)
                    .containsEntry("session_id", "s-5").containsEntry("skill", "plan");
        });
        assertThat(sentToPeer).as("nothing cancelled without auto-kill").isEmpty();
        verify(tracker, never()).killSession(anyString(), anyString());
    }

    @Test
    void aV1CallerAndAV03CallerSendingTheSameRequestCreateTheSameTask() {
        for (int i = 1; i <= 5; i++) {
            A2aRequest request = i % 2 == 0 ? send10(i, "plan Q4") : send03(i, "plan Q4");
            lifecycle.inspect(request, i % 2 == 0 ? task10("task-" + i) : task03("task-" + i));
        }
        assertThat(check.judged.stream().map(j -> j.substring(j.lastIndexOf(' ') + 1)).distinct())
                .as("one message hash at both versions").hasSize(1);
        assertThat(loopEvents()).hasSize(1);
    }

    @Test
    void anotherMessageIsAnotherTask() {
        for (int i = 1; i <= 10; i++) {
            lifecycle.inspect(send03(i, "plan Q" + i), task03("task-" + i));
        }
        assertThat(check.judged).hasSize(10);
        assertThat(loopEvents()).isEmpty();
    }

    /** Polls, resubscriptions and messages into a known task are not creations: none of them is judged. */
    @Test
    void pollsAndMessagesIntoATaskAreNeverJudged() {
        lifecycle.inspect(send03(1, "plan Q4"), task03("task-1"));
        check.judged.clear();

        for (int i = 0; i < 20; i++) {
            A2aRequest poll = A2aRequest.builder().workspaceId("t1").apiKeyId("k1").targetAgentId("planner")
                    .operation("tasks/get").sessionId("s-1").params(Map.of("id", "task-1")).build();
            lifecycle.inspect(poll, task03("task-1"));
        }
        A2aRequest resubscribe = A2aRequest.builder().workspaceId("t1").apiKeyId("k1").targetAgentId("planner")
                .operation("tasks/resubscribe").sessionId("s-1").params(Map.of("id", "task-1")).build();
        drain(lifecycle.guard(resubscribe, events("""
                {"kind":"status-update","taskId":"task-1","status":{"state":"working"}}""")));
        for (int i = 0; i < 6; i++) {
            A2aRequest more = send03(10 + i, "and also this");
            @SuppressWarnings("unchecked")
            Map<String, Object> message = new HashMap<>((Map<String, Object>) more.getParams().get("message"));
            message.put("taskId", "task-1");
            more.setParams(Map.of("message", message));
            lifecycle.inspect(more, task03("task-1"));
        }

        assertThat(check.judged).isEmpty();
        assertThat(loopEvents()).isEmpty();
    }

    @Test
    void aMessageAnsweredWithAMessageCreatesNoTask() {
        for (int i = 1; i <= 6; i++) {
            lifecycle.inspect(send03(i, "hello"), A2aResponse.builder().httpStatus(200).body(json("""
                    {"kind":"message","messageId":"r-1","role":"agent","parts":[{"kind":"text","text":"hi"}]}"""))
                    .build());
        }
        assertThat(check.judged).isEmpty();
    }

    @Test
    void withAutoKillTheNewTaskIsCancelledAtThePeerAndTheSessionKilled() {
        check.autoKill = true;
        for (int i = 1; i <= 4; i++) {
            lifecycle.inspect(send03(i, "plan Q4"), task03("task-" + i));
        }

        A2aResponse answer = lifecycle.inspect(send03(5, "plan Q4"), task03("task-5"));

        assertThat(answer.getHttpStatus()).isEqualTo(429);
        assertThat(answer.getErrorCode()).isEqualTo("A2A_LOOP_DETECTED");
        assertThat(answer.getErrorMessage()).contains("Task task-5 was cancelled");
        assertThat(sentToPeer).singleElement().satisfies(cancel -> {
            assertThat(cancel.getOperation()).isEqualTo("tasks/cancel");
            assertThat(cancel.getParams()).isEqualTo(Map.of("id", "task-5"));
            assertThat(cancel.getTargetAgentId()).isEqualTo("planner");
            assertThat(cancel.getResolvedAgent()).isNotNull();
        });
        verify(tracker).killSession("t1", "s-5");
        assertThat(loopEvents()).singleElement().satisfies(e -> assertThat(e.payload())
                .containsEntry("auto_kill", true).containsEntry("task_cancelled", true)
                .containsEntry("session_killed", true));
    }

    @Test
    void aCancelThePeerRefusesIsSaidSo() {
        check.autoKill = true;
        A2aFilter refusing = (request, chain) -> A2aResponse.builder().httpStatus(502).errorCode("A2A_UPSTREAM_ERROR")
                .build();
        lifecycle.setCreationCheck(check, tracker, () -> refusing);
        A2aResponse answer = null;
        for (int i = 1; i <= 5; i++) {
            answer = lifecycle.inspect(send03(i, "plan Q4"), task03("task-" + i));
        }
        assertThat(answer.getErrorCode()).isEqualTo("A2A_LOOP_DETECTED");
        assertThat(answer.getErrorMessage()).contains("Task task-5 was not cancelled at the agent");
        assertThat(loopEvents()).singleElement().satisfies(e -> assertThat(e.payload())
                .containsEntry("task_cancelled", false));
    }

    @Test
    void aStreamedCreationLoopEndsTheStreamWithTheRefusal() {
        check.autoKill = true;
        for (int i = 1; i <= 4; i++) {
            drain(lifecycle.guard(stream(i), events("""
                    {"kind":"task","id":"task-%d","status":{"state":"submitted"}}""".formatted(i), """
                    {"kind":"status-update","taskId":"task-%d","status":{"state":"working"}}""".formatted(i))));
        }

        List<A2aStreamEvent> fifth = drain(lifecycle.guard(stream(5), events("""
                {"kind":"task","id":"task-5","status":{"state":"submitted"}}""", """
                {"kind":"status-update","taskId":"task-5","status":{"state":"working"}}""")));

        assertThat(fifth).singleElement().satisfies(e -> assertThat(e.data()).contains("\"code\":\"a2a_loop_detected\"").contains("Task task-5 was cancelled"));
        assertThat(sentToPeer).singleElement().satisfies(c -> assertThat(c.getParams()).containsEntry("id", "task-5"));
        verify(tracker).killSession("t1", "s-5");
        assertThat(check.judged).as("one judgment per stream").hasSize(5);
    }

    @Test
    void aCheckThatFailsDoesNotBreakTheCall() {
        check.failure = new IllegalStateException("cluster gone");
        A2aResponse answer = task03("task-1");
        assertThat(lifecycle.inspect(send03(1, "plan Q4"), answer)).isSameAs(answer);
    }

    private static A2aRequest stream(int i) {
        A2aRequest request = send03(i, "plan Q4");
        request.setOperation("message/stream");
        return request;
    }

    private static Iterator<A2aStreamEvent> events(String... data) {
        return java.util.Arrays.stream(data).map(A2aStreamEvent::of).iterator();
    }

    private static List<A2aStreamEvent> drain(Iterator<A2aStreamEvent> events) {
        List<A2aStreamEvent> out = new ArrayList<>();
        events.forEachRemaining(out::add);
        return out;
    }
}
