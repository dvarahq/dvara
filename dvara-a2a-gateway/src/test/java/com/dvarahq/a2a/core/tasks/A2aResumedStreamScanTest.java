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
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.pii.PiiEdit;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A value split at a stream's break is still caught when the caller resumes the task.
 *
 * <p>The connection drops after the peer sent {@code alexander.hamilton@treasury}; the caller resubscribes and the
 * peer continues with {@code .example.com}. Each half on its own is not an address. The guard for the resumed
 * stream must scan the continuation together with the end of what the task already sent, or the rest of the
 * address reaches the caller unredacted.
 *
 * <p>Driven by a real email pattern: a fake that matches a literal matches either half and says nothing about the
 * break.
 */
class A2aResumedStreamScanTest {

    private static final String TASK = "task-1690";
    private static final String HEAD = "Contact alexander.hamilton@treasury";
    private static final String TAIL = ".example.com for the figures.";

    private A2aStreamingConnector streamingConnector;
    private A2aPolicyEngine policyEngine;

    private DefaultA2aTaskService service(PiiAction action) {
        A2aCallerAuthenticator authenticator = mock(A2aCallerAuthenticator.class);
        A2aAgentRepository agents = mock(A2aAgentRepository.class);
        policyEngine = mock(A2aPolicyEngine.class);
        streamingConnector = mock(A2aStreamingConnector.class);
        DefaultA2aTaskService service = new DefaultA2aTaskService(authenticator, agents,
                mock(SecretProvider.class), policyEngine, new EmailEnforcer(action), mock(A2aAuditWriter.class),
                mock(A2aHopRepository.class), mock(A2aUpstreamConnector.class), streamingConnector,
                new A2aStreamingProperties());
        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId("ws-1690").name("ci-key").build());
        when(agents.findByAgentIdAndWorkspaceId("researcher", "ws-1690")).thenReturn(
                Optional.of(A2aAgent.builder().agentId("researcher").workspaceId("ws-1690")
                        .endpointUrl("https://researcher.example.com/a2a")
                        .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build()));
        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
        return service;
    }

    @Test
    void redactCatchesAnAddressSplitAtTheBreak() {
        DefaultA2aTaskService service = service(PiiAction.REDACT);

        String first = connect(service, artifact(HEAD));
        String resumed = connect(service, artifact(TAIL));

        assertThat(first).as("half an address is not an address").contains("alexander.hamilton@treasury");
        assertThat(resumed)
                .as("the rest of the address must not reach the caller after a resume")
                .doesNotContain("example.com")
                .contains("[REDACTED_EMAIL]")
                .contains("for the figures.");
    }

    @Test
    void blockRefusesTheResumedStream() {
        DefaultA2aTaskService service = service(PiiAction.BLOCK);

        connect(service, artifact(HEAD));
        String resumed = connect(service, artifact(TAIL));

        assertThat(resumed).doesNotContain("example.com").contains("a2a_pii_detected");
    }

    @Test
    void theCarryIsKeptPerTaskAndDoesNotJoinAnotherTask() {
        DefaultA2aTaskService service = service(PiiAction.REDACT);

        connect(service, artifact(HEAD));
        // Another task of the same agent continues with text that would complete the address.
        String other = connect(service, "other-task", artifact("other-task", TAIL));

        assertThat(other).contains(".example.com for the figures.").doesNotContain("[REDACTED_EMAIL]");
    }

    @Test
    void textWithNoValueAcrossTheBreakIsUntouched() {
        DefaultA2aTaskService service = service(PiiAction.REDACT);

        connect(service, artifact("The first half of the answer, "));
        String resumed = connect(service, artifact("and the second half."));

        assertThat(resumed).contains("and the second half.").doesNotContain("REDACTED");
    }

    /**
     * A resume is authorised again, from scratch. A policy that changed while the caller was away takes
     * effect on the resumed stream, and the peer is not called.
     */
    @Test
    void aResumeIsAuthorisedAgain() {
        DefaultA2aTaskService service = service(PiiAction.REDACT);
        connect(service, artifact(HEAD));

        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.deny("revoked while away"));
        org.mockito.Mockito.clearInvocations(streamingConnector);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.resubscribe(request(TASK)))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_POLICY_DENIED"));
        org.mockito.Mockito.verify(streamingConnector, org.mockito.Mockito.never()).openStream(any());
    }

    // ------------------------------------------------------------------ helpers

    /** One connection: resubscribe, read what the peer sends until it stops, then the stream closes. */
    private String connect(DefaultA2aTaskService service, A2aStreamEvent... events) {
        return connect(service, TASK, events);
    }

    private String connect(DefaultA2aTaskService service, String task, A2aStreamEvent... events) {
        when(streamingConnector.openStream(any())).thenReturn(List.of(events).iterator());
        Iterator<A2aStreamEvent> stream = service.resubscribe(request(task));
        StringBuilder seen = new StringBuilder();
        while (stream.hasNext()) {
            A2aStreamEvent e = stream.next();
            if (e != null && e.data() != null) {
                seen.append(e.data());
            }
        }
        if (stream instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
                // the guard's close is best effort
            }
        }
        return seen.toString();
    }

    private static A2aRequest request(String task) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", task);
        return A2aRequest.builder().targetAgentId("researcher").principal("raw-key")
                .operation("tasks/resubscribe").params(params).sessionId("s1").traceId("tr1").build();
    }

    private static A2aStreamEvent artifact(String text) {
        return artifact(TASK, text);
    }

    private static A2aStreamEvent artifact(String task, String text) {
        return A2aStreamEvent.of("{\"jsonrpc\":\"2.0\",\"result\":{\"kind\":\"artifact-update\",\"taskId\":\"" + task
                + "\",\"artifact\":{\"artifactId\":\"answer\",\"parts\":[{\"kind\":\"text\",\"text\":\"" + text
                + "\"}]}}}");
    }

    /** Matches a whole email address and nothing less, with real spans. */
    private record EmailEnforcer(PiiAction action) implements PiiEnforcer {

        private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public PiiAction resolvedAction(String workspaceId) { return action; }

        @Override
        public List<PiiEdit> enforceResponseEdits(String content, String workspaceId) {
            List<PiiEdit> edits = new ArrayList<>();
            if (content == null) {
                return edits;
            }
            var m = EMAIL.matcher(content);
            while (m.find()) {
                if (action == PiiAction.BLOCK) {
                    throw new GatewayException("PII_DETECTED", "Response blocked: PII detected");
                }
                edits.add(new PiiEdit(m.start(), m.end(), "[REDACTED_EMAIL]"));
            }
            return edits;
        }

        @Override
        public String enforceResponseBlob(String content, String workspaceId) {
            return content == null ? null : EMAIL.matcher(content).replaceAll("[REDACTED_EMAIL]");
        }
    }
}
