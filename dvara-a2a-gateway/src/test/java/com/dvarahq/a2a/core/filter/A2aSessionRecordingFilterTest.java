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

import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class A2aSessionRecordingFilterTest {

    private final A2aSessionTracker tracker = mock(A2aSessionTracker.class);
    private final A2aSessionRecordingFilter filter = new A2aSessionRecordingFilter(tracker);

    @Test
    void killedSession_isBlocked() {
        when(tracker.isKilled("t1", "s1")).thenReturn(true);
        A2aRequest request = A2aRequest.builder().workspaceId("t1").sessionId("s1").build();
        assertThatThrownBy(() -> filter.filter(request, req -> A2aResponse.builder().httpStatus(200).build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_SESSION_KILLED"));
    }

    @Test
    void liveSession_recordsHopAfterForward() {
        when(tracker.isKilled("t1", "s1")).thenReturn(false);
        A2aRequest request = A2aRequest.builder().workspaceId("t1").sessionId("s1").targetAgentId("a").build();
        A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

        A2aResponse response = filter.filter(request, terminal);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        verify(tracker).recordHop(any(A2aRequest.class), any(A2aResponse.class));
    }
}
