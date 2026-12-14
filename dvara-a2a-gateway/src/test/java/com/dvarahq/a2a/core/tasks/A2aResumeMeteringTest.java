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

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.a2a.core.A2aDoorwayControls;
import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.streaming.A2aTaskStreamLedger;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A resumed A2A stream is metered and summarised as a continuation of its task.
 *
 * <p>Each {@code tasks/resubscribe} used to count as a new hop against the workspace's cap, and its summary covered
 * only its own connection. A resume of a task this pod has metered is now authorised again but not counted again,
 * and its summary names the earlier summaries and carries the task's totals. A resume this pod knows nothing about
 * is metered as before and says the continuation is unknown.
 */
class A2aResumeMeteringTest {

    private static final String WS = "ws-3085";
    private static final String TASK = "task-3085";

    private A2aStreamingConnector streamingConnector;
    private A2aPolicyEngine policyEngine;
    private A2aAuditWriter auditWriter;
    private AtomicInteger capCounted;
    private A2aTaskStreamLedger ledger;

    @BeforeEach
    void setUp() {
        capCounted = new AtomicInteger();
        ledger = new A2aTaskStreamLedger();
    }

    private DefaultA2aTaskService service() {
        A2aAgentRepository agents = mock(A2aAgentRepository.class);
        policyEngine = mock(A2aPolicyEngine.class);
        streamingConnector = mock(A2aStreamingConnector.class);
        auditWriter = mock(A2aAuditWriter.class);
        PiiEnforcer pii = mock(PiiEnforcer.class);
        when(pii.resolvedAction(any())).thenReturn(PiiAction.REDACT);
        DefaultA2aTaskService service = new DefaultA2aTaskService(mock(A2aCallerAuthenticator.class), agents,
                mock(SecretProvider.class), policyEngine, pii, auditWriter, mock(A2aHopRepository.class),
                mock(A2aUpstreamConnector.class), streamingConnector, new A2aStreamingProperties());
        when(agents.findByAgentIdAndWorkspaceId("researcher", WS)).thenReturn(
                Optional.of(A2aAgent.builder().agentId("researcher").workspaceId(WS)
                        .endpointUrl("https://researcher.example.com/a2a")
                        .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build()));
        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
        A2aFilter auth = (request, chain) -> {
            request.setWorkspaceId(WS);
            request.setPrincipal("ci-key");
            return chain.doFilter(request);
        };
        // The workspace's hop cap: counts every request it admits, as A2aCapFilter does.
        A2aFilter cap = (request, chain) -> {
            capCounted.incrementAndGet();
            return chain.doFilter(request);
        };
        service.setDoorwayControls(new A2aDoorwayControls(auth, cap, null));
        service.setTaskLedger(ledger);
        return service;
    }

    @Test
    void aTaskResumedTwiceOnOnePodIsOneHopForTheCap() {
        DefaultA2aTaskService service = service();

        connect(service, "first part, ");
        connect(service, "second part, ");
        connect(service, "third part.");

        assertThat(capCounted).as("the first connection is the hop; the two resumes continue it").hasValue(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theLastSummaryNamesTheEarlierOnesAndCoversTheWholeTask() {
        DefaultA2aTaskService service = service();

        connect(service, "first part, ");
        connect(service, "second part, ");
        connect(service, "third part.");

        List<AuditEvent> summaries = summaries();
        assertThat(summaries).hasSize(3);
        Map<String, Object> last = summaries.get(2).payload();
        assertThat(last).containsEntry("continuation", "linked").containsEntry("task_part", 3);
        assertThat((List<String>) last.get("continues_summaries"))
                .containsExactly(summaries.get(0).eventId(), summaries.get(1).eventId());
        Map<String, Object> totals = (Map<String, Object>) last.get("task_totals");
        assertThat(totals).containsEntry("parts", 3).containsEntry("event_count", 3L);
        assertThat(totals.get("response_bytes")).isEqualTo(
                bytes("first part, ") + bytes("second part, ") + bytes("third part."));
        // The earlier summaries are not rewritten: each still says only what it said when it was written.
        assertThat(summaries.get(0).payload()).containsEntry("task_part", 1);
        assertThat((Map<String, Object>) summaries.get(0).payload().get("task_totals")).containsEntry("parts", 1);
    }

    @Test
    void aResumeThisPodHasNoRecordOfIsMeteredAndSaysTheContinuationIsUnknown() {
        DefaultA2aTaskService service = service();

        connect(service, "the rest of an answer that started on another pod.");

        assertThat(capCounted).hasValue(1);
        Map<String, Object> summary = summaries().getFirst().payload();
        assertThat(summary).containsEntry("continuation", "unknown").containsEntry("task_part", 1)
                .doesNotContainKey("continues_summaries");
    }

    @Test
    void aResumeOfATaskTheStreamingDoorwayMeteredIsAContinuation() {
        // message:stream records its part in the same ledger (DefaultA2aStreamingService).
        ledger.record(WS, "researcher", TASK, new A2aTaskStreamLedger.Part("summary-of-the-stream", 4, 400, 0, 0,
                false));
        DefaultA2aTaskService service = service();

        connect(service, "the rest.");

        assertThat(capCounted).as("the stream was the hop").hasValue(0);
        assertThat(summaries().getFirst().payload()).containsEntry("continuation", "linked")
                .containsEntry("continues_summaries", List.of("summary-of-the-stream"))
                .containsEntry("task_part", 2);
    }

    @Test
    void aRefusedResumeIsARefusalAndIsNotAPartOfTheTask() {
        DefaultA2aTaskService service = service();
        connect(service, "first part.");
        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.deny("revoked while away"));

        assertThatThrownBy(() -> service.resubscribe(request()))
                .hasMessageContaining("revoked while away");
        assertThat(ledger.find(WS, "researcher", TASK)).get()
                .satisfies(t -> assertThat(t.parts()).isEqualTo(1));
        assertThat(summaries()).hasSize(1);
    }

    // ------------------------------------------------------------------ helpers

    private void connect(DefaultA2aTaskService service, String text) {
        when(streamingConnector.openStream(any())).thenReturn(List.of(artifact(text)).iterator());
        Iterator<A2aStreamEvent> stream = service.resubscribe(request());
        while (stream.hasNext()) {
            stream.next();
        }
        if (stream instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private List<AuditEvent> summaries() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, atLeastOnce()).write(events.capture());
        return events.getAllValues().stream()
                .filter(e -> A2aAuditEvents.STREAM_SUMMARY.equals(e.eventType())).toList();
    }

    private static A2aRequest request() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", TASK);
        return A2aRequest.builder().targetAgentId("researcher").principal("raw-key")
                .operation("tasks/resubscribe").params(params).sessionId("s1").traceId("tr1").build();
    }

    private static A2aStreamEvent artifact(String text) {
        return A2aStreamEvent.of("{\"jsonrpc\":\"2.0\",\"result\":{\"kind\":\"artifact-update\",\"taskId\":\"" + TASK
                + "\",\"artifact\":{\"artifactId\":\"answer\",\"parts\":[{\"kind\":\"text\",\"text\":\"" + text
                + "\"}]}}}");
    }

    private static long bytes(String text) {
        return artifact(text).data().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }
}
