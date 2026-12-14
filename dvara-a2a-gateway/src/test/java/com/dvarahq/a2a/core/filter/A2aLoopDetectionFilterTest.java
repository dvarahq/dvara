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

import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class A2aLoopDetectionFilterTest {

    private final A2aLoopDetector detector = mock(A2aLoopDetector.class);
    private final A2aSessionTracker tracker = mock(A2aSessionTracker.class);
    private final A2aAuditWriter auditWriter = mock(A2aAuditWriter.class);
    private final A2aLoopDetectionFilter filter = new A2aLoopDetectionFilter(detector, tracker, auditWriter);
    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

    @Test
    void loopDetected_killsSession_emitsAudit_andThrows() {
        A2aRequest request = A2aRequest.builder().workspaceId("t1").sessionId("s1").targetAgentId("a").build();
        A2aLoopDetectionResult cycle = A2aLoopDetectionResult.detected("cycle", "A->B->A", "s1");
        when(detector.evaluate(request)).thenReturn(cycle);
        when(detector.killsSession(request, cycle)).thenReturn(true);

        assertThatThrownBy(() -> filter.filter(request, terminal))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_LOOP_DETECTED"));
        verify(tracker).killSession("t1", "s1");

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("A2A_LOOP_DETECTED");
        assertThat(event.getValue().payload()).containsEntry("loop_type", "cycle").containsEntry("session_killed", true);
    }

    /** With auto-kill off for the hop's key or workspace, the loop is refused and the session goes on. */
    @Test
    void loopDetectedWithAutoKillOff_refusesButKeepsTheSession() {
        A2aRequest request = A2aRequest.builder().workspaceId("t1").apiKeyId("k1").sessionId("s1")
                .targetAgentId("a").build();
        A2aLoopDetectionResult repeat = A2aLoopDetectionResult.detected("repetition", "Hop 'a::' repeated", "s1");
        when(detector.evaluate(request)).thenReturn(repeat);
        when(detector.killsSession(request, repeat)).thenReturn(false);

        assertThatThrownBy(() -> filter.filter(request, terminal))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_LOOP_DETECTED"));
        verify(tracker, org.mockito.Mockito.never()).killSession(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().payload()).containsEntry("session_killed", false).containsEntry("api_key_id", "k1");
    }

    /** The hop rate is overload, not a loop: its own code, no kill, no loop audit event. */
    @Test
    void aRateVerdictIsRefusedWithItsOwnCodeAndDoesNotKillTheSession() {
        A2aRequest request = A2aRequest.builder().workspaceId("t1").sessionId("s1").targetAgentId("a").build();
        when(detector.evaluate(request)).thenReturn(
                A2aLoopDetectionResult.detected("rate", "Exceeded 60 hops/minute in session", "s1"));

        assertThatThrownBy(() -> filter.filter(request, terminal))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_SESSION_RATE_LIMITED"));
        verify(tracker, org.mockito.Mockito.never()).killSession(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
        verify(auditWriter, org.mockito.Mockito.never()).write(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void noLoop_proceeds() {
        A2aRequest request = A2aRequest.builder().sessionId("s1").targetAgentId("a").build();
        when(detector.evaluate(request)).thenReturn(A2aLoopDetectionResult.NO_LOOP);
        assertThat(filter.filter(request, terminal).getHttpStatus()).isEqualTo(200);
    }
}
