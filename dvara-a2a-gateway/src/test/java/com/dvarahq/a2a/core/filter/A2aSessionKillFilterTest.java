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

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A killed session is refused before the cap and approval filters count or park the hop. */
class A2aSessionKillFilterTest {

    private final A2aSessionTracker tracker = mock(A2aSessionTracker.class);
    private final A2aSessionKillFilter filter = new A2aSessionKillFilter(tracker);

    @Test
    void aKilledSessionIsRefusedBeforeTheRestOfTheChain() {
        when(tracker.isKilled("t1", "s1")).thenReturn(true);
        AtomicBoolean reachedTheRest = new AtomicBoolean();
        A2aRequest request = A2aRequest.builder().workspaceId("t1").sessionId("s1").build();

        assertThatThrownBy(() -> filter.filter(request, req -> {
            reachedTheRest.set(true);
            return A2aResponse.builder().httpStatus(200).build();
        }))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_SESSION_KILLED"));
        assertThat(reachedTheRest).as("the cap and approval filters must not see the hop").isFalse();
    }

    @Test
    void aLiveSessionPassesThrough() {
        when(tracker.isKilled("t1", "s1")).thenReturn(false);
        A2aRequest request = A2aRequest.builder().workspaceId("t1").sessionId("s1").build();

        assertThat(filter.filter(request, req -> A2aResponse.builder().httpStatus(200).build()).getHttpStatus())
                .isEqualTo(200);
    }

    /** A session killed on the MCP or LLM plane is killed here too. */
    @Test
    void aSessionKilledOnAnotherPlaneIsRefused() {
        var index = new com.dvarahq.gateway.core.session.SessionKillIndex(null, java.time.Duration.ofHours(24));
        index.killLocal("t1", "s1");
        A2aSessionKillFilter withIndex = new A2aSessionKillFilter(tracker, index);

        assertThatThrownBy(() -> withIndex.filter(A2aRequest.builder().workspaceId("t1").sessionId("s1").build(),
                req -> A2aResponse.builder().httpStatus(200).build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_SESSION_KILLED"));
        assertThat(withIndex.filter(A2aRequest.builder().workspaceId("t2").sessionId("s1").build(),
                req -> A2aResponse.builder().httpStatus(200).build()).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void itRunsInsideAuditAndBeforePolicyCapAndApproval() {
        // audit 410, policy 450, cap 550, approval 600
        assertThat(filter.order()).isGreaterThan(410).isLessThan(450);
    }
}
