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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.a2a.core.tasks.A2aTaskLifecycle;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** On message:send, a finished task stays finished, in both directions. */
class A2aTaskStateFilterTest {

    private final A2aTaskStateFilter filter = new A2aTaskStateFilter(
            new A2aTaskLifecycle(mock(A2aAuditWriter.class), mock(WorkspaceRepository.class)));

    private static A2aRequest send(String taskId) {
        Map<String, Object> message = taskId == null ? Map.of("role", "user", "parts", List.of())
                : Map.of("role", "user", "taskId", taskId, "parts", List.of());
        return A2aRequest.builder().workspaceId("t1").targetAgentId("planner").operation("message/send")
                .params(Map.of("message", message)).build();
    }

    private static A2aResponse answer(String state) {
        return A2aResponse.builder().httpStatus(200)
                .body(Map.of("task", Map.of("id", "task-1", "status", Map.of("state", state)))).build();
    }

    @Test
    void sitsJustOutsideTheUpstreamConnector() {
        assertThat(filter.order()).isBetween(901, 999);
    }

    @Test
    void aFollowUpIntoACompletedTaskNeverReachesThePeer() {
        filter.filter(send(null), r -> answer("TASK_STATE_COMPLETED"));
        AtomicInteger peerCalls = new AtomicInteger();

        A2aResponse refused = filter.filter(send("task-1"), r -> {
            peerCalls.incrementAndGet();
            return answer("TASK_STATE_WORKING");
        });

        assertThat(refused.getErrorCode()).isEqualTo("A2A_TASK_TERMINAL");
        assertThat(peerCalls).hasValue(0);
    }

    @Test
    void aPeerRestartingACompletedTaskIsRefused() {
        filter.filter(send(null), r -> answer("TASK_STATE_COMPLETED"));

        A2aResponse refused = filter.filter(send(null), r -> answer("TASK_STATE_SUBMITTED"));

        assertThat(refused.getErrorCode()).isEqualTo("A2A_TASK_POST_TERMINAL_UPDATE");
    }
}
