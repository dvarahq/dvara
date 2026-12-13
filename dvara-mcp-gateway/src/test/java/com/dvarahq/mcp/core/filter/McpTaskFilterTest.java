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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.tasks.McpTaskHandles;
import com.dvarahq.mcp.core.tasks.McpTasks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * A task a server creates is given the gateway's sealed handle and recorded; a task is used only by the caller
 * that created it ("only the creating key may read or update a task"); an update and a cancel are recorded; a task
 * the call did not negotiate is recorded when the connector refuses it.
 */
class McpTaskFilterTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-07T12:00:00Z"), ZoneOffset.UTC);
    private final McpTaskHandles handles = McpTaskHandles.fromAuditSecret("secret", Duration.ofDays(7), CLOCK);
    private AuditWriter audit;
    private McpTaskFilter filter;
    private final AtomicInteger reachedUpstream = new AtomicInteger();

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        filter = new McpTaskFilter(handles, audit, CLOCK);
    }

    private McpResponse run(McpRequest request, Map<String, Object> body) {
        return filter.filter(request, r -> {
            reachedUpstream.incrementAndGet();
            return McpResponse.builder().httpStatus(200).body(body).build();
        });
    }

    private static McpRequest call(String apiKeyId) {
        return McpRequest.builder().workspaceId("ws-1").serverId("srv").operation("tools/call").toolName("slow")
                .apiKeyId(apiKeyId).authMethod("api_key").traceId("trace-1").build();
    }

    private static McpRequest use(String operation, String apiKeyId, String handle, String owner) {
        return McpRequest.builder().workspaceId("ws-1").serverId("srv").operation(operation).apiKeyId(apiKeyId)
                .authMethod("api_key").taskHandle(handle).taskOwner(owner).taskRef("ref-1")
                .body(Map.of("taskId", "up-1", "inputResponses", Map.of("confirm", "yes"))).build();
    }

    private List<AuditEvent> events() {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void aCreatedTaskIsGivenTheGatewaysHandleNamingItsCreatorAndIsRecorded() {
        McpResponse response = run(call("k1"), Map.of("resultType", "task", "taskId", "up-1", "status", "working",
                "ttlMs", 60_000));

        String handle = (String) response.getBody().get("taskId");
        assertThat(handle).startsWith(McpTaskHandles.PREFIX);
        McpTaskHandles.Handle opened = handles.open(handle, "ws-1").handle();
        assertThat(opened.upstreamTaskId()).isEqualTo("up-1");
        assertThat(opened.serverId()).isEqualTo("srv");
        assertThat(opened.owner()).isEqualTo("key:k1");
        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo(McpTaskFilter.CREATED_EVENT);
            assertThat(e.payload()).containsEntry("task_ref", McpTaskHandles.ref("srv", "up-1"))
                    .containsEntry("status", "working").containsEntry("ttl_ms", 60_000L)
                    .containsEntry("api_key_id", "k1").containsEntry("tool_name", "slow");
        });
    }

    /** Without a handle the caller would poll the server's own id, which nothing binds to it. */
    @Test
    void aTaskThatCannotBeGivenAHandleIsRefused() {
        McpTaskFilter unavailable = new McpTaskFilter(McpTaskHandles.UNAVAILABLE, audit, CLOCK);

        McpResponse response = unavailable.filter(call("k1"), r -> McpResponse.builder().httpStatus(200)
                .body(Map.of("resultType", "task", "taskId", "up-1", "status", "working")).build());

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpTaskFilter.NOT_CARRIED);
        assertThat(events()).singleElement().satisfies(e ->
                assertThat(e.payload()).containsEntry("reason", McpTaskFilter.NOT_SEALABLE));
    }

    @Test
    void theCreatorPollsItsTaskAndIsGivenItsOwnHandleBack() {
        McpResponse response = run(use(McpTasks.GET, "k1", "dvt1.handle", "key:k1"),
                Map.of("resultType", "complete", "taskId", "up-1", "status", "working"));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("taskId", "dvt1.handle");
        assertThat(reachedUpstream).hasValue(1);
    }

    /** Owner decision, 2026-10-04: another key of the same workspace is told the task does not exist. */
    @Test
    void anotherKeyOfTheWorkspaceIsToldTheTaskDoesNotExist() {
        for (String operation : List.of(McpTasks.GET, McpTasks.UPDATE, McpTasks.CANCEL)) {
            McpResponse response = run(use(operation, "k2", "dvt1.handle", "key:k1"), Map.of());

            assertThat(response.getHttpStatus()).as(operation).isEqualTo(404);
            assertThat(response.getErrorCode()).as(operation).isEqualTo(McpTaskFilter.NOT_FOUND);
            assertThat(response.getErrorMessage()).isEqualTo("Failed to retrieve task: Task not found");
        }
        assertThat(reachedUpstream).hasValue(0);
        assertThat(events()).hasSize(3).allSatisfy(e -> {
            assertThat(e.eventType()).isEqualTo(McpTaskFilter.REFUSED_EVENT);
            assertThat(e.payload()).containsEntry("reason", McpTaskFilter.OTHER_OWNER).containsEntry("task_ref", "ref-1");
        });
    }

    /** A task method that did not come through /mcp's task methods (the REST surface) names no owner, and is refused. */
    @Test
    void aTaskMethodWithNoOwnerIsRefused() {
        McpResponse response = run(use(McpTasks.GET, "k1", null, null), Map.of());

        assertThat(response.getErrorCode()).isEqualTo(McpTaskFilter.NOT_FOUND);
        assertThat(reachedUpstream).hasValue(0);
        assertThat(events()).singleElement().satisfies(e ->
                assertThat(e.payload()).containsEntry("reason", "unknown_task"));
    }

    @Test
    void anUpdateIsRecordedWithTheKeysItAnsweredNeverTheAnswers() {
        run(use(McpTasks.UPDATE, "k1", "dvt1.handle", "key:k1"), Map.of("resultType", "complete"));

        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo(McpTaskFilter.UPDATED_EVENT);
            assertThat(e.payload()).containsEntry("input_response_keys", List.of("confirm"))
                    .doesNotContainValue("yes");
        });
    }

    @Test
    void aCancelIsRecorded() {
        run(use(McpTasks.CANCEL, "k1", "dvt1.handle", "key:k1"), Map.of("resultType", "complete"));

        assertThat(events()).singleElement().satisfies(e ->
                assertThat(e.eventType()).isEqualTo(McpTaskFilter.CANCEL_REQUESTED_EVENT));
    }

    /** An OAuth caller is the same caller on its next token: its issuer and subject, not the token. */
    @Test
    void anOAuthCallerOwnsItsTaskByIssuerAndSubject() {
        McpRequest oauth = McpRequest.builder().workspaceId("ws-1").serverId("srv").operation(McpTasks.GET)
                .authMethod("oauth").authIssuer("https://idp").userId("alice").taskHandle("dvt1.h")
                .taskOwner("oauth:https://idp alice").build();

        assertThat(run(oauth, Map.of("taskId", "up-1")).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aTaskTheConnectorRefusedAsNotNegotiatedIsRecorded() {
        McpResponse refused = filter.filter(call("k1"), r -> McpResponse.builder().httpStatus(502)
                .errorCode("mcp_upstream_error")
                .body(Map.of("error", Map.of("code", "mcp_upstream_error", "result_type", "task"))).build());

        assertThat(refused.getHttpStatus()).isEqualTo(502);
        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo(McpTaskFilter.REFUSED_EVENT);
            assertThat(e.payload()).containsEntry("reason", McpTaskFilter.SERVER_NOT_NEGOTIATED);
        });
    }
}
