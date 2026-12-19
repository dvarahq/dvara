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
package com.dvarahq.server.web;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** The GATEWAY_RESPONSE row for a stream is written on the async dispatch, with what the tail set. */
class AuditResponseFilterTest {

    private final AuditWriter auditWriter = mock(AuditWriter.class);
    private final AuditResponseFilter filter = new AuditResponseFilter(auditWriter);

    @Test
    void aStreamIsAuditedOnItsAsyncDispatch_notAtHandoff() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.setAttribute(AccessLogFilter.ATTR_MODEL, "gpt-4o");
        request.setAttribute("workspaceId", "acme");

        filter.doFilter(request, response, (req, res) -> request.setAsyncStarted(true));
        verifyNoInteractions(auditWriter);

        request.setAsyncStarted(false);
        request.setDispatcherType(jakarta.servlet.DispatcherType.ASYNC);
        request.setAttribute(AccessLogFilter.ATTR_PROVIDER, "openai");
        request.setAttribute(AccessLogFilter.ATTR_TOKENS_TOTAL, "120");
        request.setAttribute(AccessLogFilter.ATTR_ERROR_CODE, "STREAM_ERROR");
        request.setAttribute(AccessLogFilter.ATTR_START_NANOS, System.nanoTime() - 200_000_000L);
        filter.doFilter(request, response, (req, res) -> {});

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("GATEWAY_RESPONSE");
        assertThat(event.getValue().payload())
                .containsEntry("provider", "openai")
                .containsEntry("tokens_total", "120")
                .containsEntry("error_code", "STREAM_ERROR");
        assertThat((Long) event.getValue().payload().get("latency_ms")).isGreaterThanOrEqualTo(200L);
    }

    @Test
    void aSynchronousRequestIsAuditedAtItsReturn() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {});
        verify(auditWriter).write(org.mockito.ArgumentMatchers.any(AuditEvent.class));
    }

    @Test
    void theRecordCarriesTheTraceIdTheClientSaw() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.addHeader(TraceIdFilter.HEADER, "client-trace-42");
        MockHttpServletResponse response = new MockHttpServletResponse();

        new TraceIdFilter().doFilter(request, response, (req, res) -> filter.doFilter(req, res, (r, s) -> {}));

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(response.getHeader(TraceIdFilter.HEADER)).isEqualTo("client-trace-42");
        assertThat(event.getValue().payload()).containsEntry("trace_id", "client-trace-42");
    }

    @Test
    void aStreamsRecordCarriesTheTraceIdOfItsFirstDispatch() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.setAttribute(TraceIdFilter.ATTR, "minted-on-the-first-dispatch");

        filter.doFilter(request, response, (req, res) -> request.setAsyncStarted(true));
        request.setAsyncStarted(false);
        request.setDispatcherType(jakarta.servlet.DispatcherType.ASYNC);
        filter.doFilter(request, response, (req, res) -> {});

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().payload()).containsEntry("trace_id", "minted-on-the-first-dispatch");
    }

    /** A cached answer's record says it was a hit and how close the cached request was. */
    @Test
    void aCacheHitRecordsItsStatusAndSimilarity() throws Exception {
        MockHttpServletRequest hit = new MockHttpServletRequest("POST", "/v1/chat/completions");
        filter.doFilter(hit, new MockHttpServletResponse(), (req, res) -> {
            req.setAttribute(AccessLogFilter.ATTR_CACHE_STATUS, "HIT");
            req.setAttribute(AccessLogFilter.ATTR_CACHE_SIMILARITY, 0.97);
        });
        MockHttpServletRequest miss = new MockHttpServletRequest("POST", "/v1/chat/completions");
        filter.doFilter(miss, new MockHttpServletResponse(), (req, res) -> {
            req.setAttribute(AccessLogFilter.ATTR_CACHE_STATUS, "MISS");
            req.setAttribute(AccessLogFilter.ATTR_CACHE_SIMILARITY, 0.5);
        });

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, org.mockito.Mockito.times(2)).write(events.capture());
        assertThat(events.getAllValues().get(0).payload())
                .containsEntry("cache_status", "HIT").containsEntry("cache_similarity", 0.97);
        assertThat(events.getAllValues().get(1).payload())
                .containsEntry("cache_status", "MISS").doesNotContainKey("cache_similarity");
    }

    /** What the chain throws after starting async must propagate; a return inside finally would eat it. */
    @Test
    void anExceptionAfterAsyncStarted_propagatesAndNothingIsAudited() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            request.setAsyncStarted(true);
            throw new IllegalStateException("emitter failed to initialise");
        })).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(auditWriter);
    }

    /** A failed stream's record holds the provider's status, its own code and the message. */
    @Test
    void aFailedStreamRecordsWhyItFailed() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/responses");
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> CallFailures.recordStream(request,
                new com.dvarahq.core.exception.ProviderStreamFailure(429, "Your credit balance is too low",
                        "credit_balance_exhausted", null)));

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().payload())
                .containsEntry("status", 200)
                .containsEntry("error_code", "PROVIDER_ERROR")
                .containsEntry("provider_status", 429)
                .containsEntry("provider_error_code", "credit_balance_exhausted")
                .containsEntry("error_message", "Your credit balance is too low");
    }

    /** A call that did not fail carries none of the failure fields. */
    @Test
    void aServedCallHasNoFailureFields() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {});

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().payload())
                .doesNotContainKeys("error_code", "provider_status", "provider_error_code", "error_message");
    }

    /** Every record names the API the call came in on, from the fixed list. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "/v1/chat/completions, chat_completions",
            "/v1/responses, responses",
            "/v1/messages, messages",
            "/v1/gemini/v1beta/models/gemini-2.5-pro:streamGenerateContent, gemini",
            "/v1/cursor/chat/completions, cursor",
            "/v1/embeddings, embeddings",
    })
    void theRecordNamesTheDoorway(String path, String doorway) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {});

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().payload()).containsEntry("doorway", doorway);
    }

    @Test
    void theToolsAProviderRanItself_areOnTheRecord() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/responses");
        MockHttpServletResponse response = new MockHttpServletResponse();
        java.util.Map<String, Object> hosted = java.util.Map.of("counts", java.util.Map.of("web_search_call", 1),
                "uses", java.util.List.of(java.util.Map.of("type", "web_search_call", "id", "ws_1")));

        filter.doFilter(request, response, (req, res) ->
                req.setAttribute(AuditResponseFilter.ATTR_HOSTED_TOOLS, hosted));

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().payload()).containsEntry("hosted_tools", hosted);
    }
}
