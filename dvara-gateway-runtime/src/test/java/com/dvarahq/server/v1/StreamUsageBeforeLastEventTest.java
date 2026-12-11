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
package com.dvarahq.server.v1;

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.cache.ResponseCache;
import com.dvarahq.core.cost.CostCalculationService;
import com.dvarahq.core.cost.CostEstimator;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.filter.RequestPipeline;
import com.dvarahq.core.guardrail.StreamingResponseEnforcer;
import com.dvarahq.core.metering.TokenUsageRecord;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.routing.PriorityAdmissionController;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AccessLogFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

/**
 * On every streaming doorway, a stream that ends whole has its usage row saved before its last event is written,
 * so a process that stops straight after the client got the answer has already kept what it cost. A save that
 * fails ends the stream with the doorway's error event and never with its last event. A stream the client leaves
 * is still recorded, as far as it was sent.
 */
@WebMvcTest({ChatCompletionController.class, ResponsesController.class, MessagesController.class,
        GeminiController.class})
@Import(TestMetricsConfig.class)
class StreamUsageBeforeLastEventTest {

    private static final String GEMINI_STREAM = "/v1/gemini/v1beta/models/gemini-3.8-flash:streamGenerateContent";

    @Autowired MockMvc mockMvc;

    @MockitoBean ProviderDispatcher dispatcher;
    @MockitoBean RequestPipeline requestPipeline;
    @MockitoBean ResponseCache responseCache;
    @MockitoBean com.dvarahq.core.metering.TokenUsageRepository tokenUsageRepository;
    @MockitoBean CostCalculationService costCalculationService;
    @MockitoBean CostEstimator costEstimator;
    @MockitoBean PiiEnforcer piiEnforcer;
    @MockitoBean RateLimiter rateLimiter;
    @MockitoBean StreamingResponseEnforcer streamingResponseEnforcer;
    @MockitoBean AuditWriter auditWriter;
    @MockitoBean PriorityAdmissionController priorityAdmissionController;
    @MockitoBean com.dvarahq.core.metering.WorkspaceUsageListener usageListener;
    @MockitoBean com.dvarahq.core.metering.CallOutcomeListener outcomeListener;

    private final Upstream upstream = new Upstream();
    /** The request's response, so a save can see what the client had been sent when it ran. */
    private final AtomicReference<MvcResult> started = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        when(responseCache.get(any())).thenReturn(Optional.empty());
        when(requestPipeline.preDispatch(any(ChatRequest.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(requestPipeline.postDispatch(any(ChatRequest.class), any(ChatResponse.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(1));
        when(streamingResponseEnforcer.wrap(any(), any(), any())).thenAnswer(i -> i.getArgument(0));
        when(dispatcher.streamChat(any())).thenReturn(upstream);
    }

    // --- the row is saved before the last event --------------------------------------------------------------

    @Test
    void chatCompletions_savesTheRowBeforeDone() throws Exception {
        assertSavedBefore(chat(), "[DONE]");
    }

    @Test
    void responses_savesTheRowBeforeResponseCompleted() throws Exception {
        assertSavedBefore(responses(), "response.completed");
    }

    @Test
    void messages_savesTheRowBeforeMessageStop() throws Exception {
        assertSavedBefore(messages(), "message_stop");
    }

    @Test
    void gemini_savesTheRowBeforeTheFinalResponse() throws Exception {
        assertSavedBefore(gemini(), "finishReason");
    }

    // --- a save that fails ends the stream with an error, not its last event ---------------------------------

    @Test
    void chatCompletions_aSaveThatFails_endsWithAnErrorEvent_andNoDone() throws Exception {
        String body = failingSave(chat());
        assertThat(body).contains("data:{\"error\":{").contains("\"code\":\"usage_not_recorded\"")
                .contains("\"type\":\"gateway_error\"");
        assertThat(body).doesNotContain("[DONE]");
    }

    @Test
    void responses_aSaveThatFails_endsWithResponseFailed_notCompleted() throws Exception {
        String body = failingSave(responses());
        assertThat(body).contains("event:response.failed").contains("\"code\":\"usage_not_recorded\"");
        assertThat(body).doesNotContain("response.completed");
    }

    @Test
    void messages_aSaveThatFails_endsWithAMessagesApiError_andNoMessageStop() throws Exception {
        String body = failingSave(messages());
        assertThat(body).contains("event:error").contains("\"type\":\"api_error\"")
                .contains("\"code\":\"usage_not_recorded\"");
        assertThat(body).doesNotContain("message_stop");
    }

    @Test
    void gemini_aSaveThatFails_endsWithAGoogleError_andNoFinish() throws Exception {
        String body = failingSave(gemini());
        assertThat(body).contains("\"code\":500").contains("usage_not_recorded");
        assertThat(body).doesNotContain("finishReason");
    }

    // --- a stream the client leaves is still recorded, as sent ------------------------------------------------

    @Test
    void chatCompletions_aClientThatLeaves_stillHasWhatWasSentRecorded() throws Exception {
        assertLeftStreamRecorded(chat());
    }

    @Test
    void messages_aClientThatLeaves_stillHasWhatWasSentRecorded() throws Exception {
        assertLeftStreamRecorded(messages());
    }

    // -------------------------------------------------------------------------

    private void assertSavedBefore(MockHttpServletRequestBuilder builder, String lastEvent) throws Exception {
        AtomicReference<String> sentAtSave = new AtomicReference<>();
        doAnswer(inv -> {
            sentAtSave.set(started.get().getResponse().getContentAsString());
            return null;
        }).when(tokenUsageRepository).save(any());

        String body = run(builder);

        assertThat(body).as("the stream still ends whole").contains(lastEvent).doesNotContain("usage_not_recorded");
        assertThat(sentAtSave.get()).as("the row was saved").isNotNull();
        assertThat(sentAtSave.get()).as("what the client had when the row was saved").contains("first")
                .doesNotContain(lastEvent);
        verify(tokenUsageRepository).save(any());   // once: the tail does not save it again
    }

    private String failingSave(MockHttpServletRequestBuilder builder) throws Exception {
        doThrow(new IllegalStateException("the spool is full")).when(tokenUsageRepository).save(any());
        MvcResult result = runForResult(builder);
        assertThat(result.getRequest().getAttribute(AccessLogFilter.ATTR_ERROR_CODE))
                .isEqualTo("USAGE_NOT_RECORDED");
        verify(tokenUsageRepository).save(any());   // one attempt, never a second row
        return result.getResponse().getContentAsString();
    }

    private void assertLeftStreamRecorded(MockHttpServletRequestBuilder builder) throws Exception {
        upstream.holdLast();
        MvcResult async = mockMvc.perform(builder.contentType(MediaType.APPLICATION_JSON))
                .andExpect(request().asyncStarted()).andReturn();
        assertThat(upstream.parked.await(5, TimeUnit.SECONDS)).as("the stream is under way").isTrue();
        // The client goes away: the container reports the broken connection through the async listeners.
        MockAsyncContext ctx = (MockAsyncContext) async.getRequest().getAsyncContext();
        for (jakarta.servlet.AsyncListener listener : ctx.getListeners()) {
            listener.onError(new jakarta.servlet.AsyncEvent(ctx, new java.io.IOException("Broken pipe")));
        }
        upstream.release();

        ArgumentCaptor<TokenUsageRecord> row = ArgumentCaptor.forClass(TokenUsageRecord.class);
        verify(tokenUsageRepository, timeout(5000)).save(row.capture());
        assertThat(row.getValue().getOutputTokens()).as("what was sent is billed").isPositive();
        assertThat(row.getValue().isEstimated()).isTrue();
    }

    private String run(MockHttpServletRequestBuilder builder) throws Exception {
        return runForResult(builder).getResponse().getContentAsString();
    }

    /** Holds the last chunk until the request is in hand, so a save can read what was sent. */
    private MvcResult runForResult(MockHttpServletRequestBuilder builder) throws Exception {
        upstream.holdLast();
        MvcResult async = mockMvc.perform(builder.contentType(MediaType.APPLICATION_JSON))
                .andExpect(request().asyncStarted()).andReturn();
        started.set(async);
        upstream.release();
        return mockMvc.perform(asyncDispatch(async)).andReturn();
    }

    private static MockHttpServletRequestBuilder chat() {
        return post("/v1/chat/completions").content("""
                {"model": "gpt-4o", "stream": true, "messages": [{"role": "user", "content": "Hi"}]}
                """);
    }

    private static MockHttpServletRequestBuilder responses() {
        return post("/v1/responses").content("""
                {"model": "gpt-4o", "stream": true, "input": "Hi"}
                """);
    }

    private static MockHttpServletRequestBuilder messages() {
        return post("/v1/messages").header("anthropic-version", "2023-06-01").content("""
                {"model": "claude-sonnet-4-5", "max_tokens": 100, "stream": true,
                 "messages": [{"role": "user", "content": "Hi"}]}
                """);
    }

    private static MockHttpServletRequestBuilder gemini() {
        return post(GEMINI_STREAM).queryParam("alt", "sse")
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON).content("""
                {"contents": [{"role": "user", "parts": [{"text": "Hi"}]}]}
                """);
    }

    /** Two text chunks and the finish; the finish waits until the test lets it go. */
    static final class Upstream implements Iterator<SseChunk>, AutoCloseable {
        private final List<SseChunk> chunks = List.of(
                SseChunk.builder().id("c1").model("gpt-4o").delta("first ").done(false).build(),
                SseChunk.builder().id("c1").model("gpt-4o").delta("second").done(false).build(),
                SseChunk.builder().id("c1").model("gpt-4o").finishReason("stop").done(true).build());
        final CountDownLatch parked = new CountDownLatch(1);
        private CountDownLatch go = new CountDownLatch(0);
        int read;

        void holdLast() {
            go = new CountDownLatch(1);
        }

        void release() {
            go.countDown();
        }

        @Override
        public boolean hasNext() {
            if (read == chunks.size() - 1) {
                parked.countDown();
                try {
                    go.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return read < chunks.size();
        }

        @Override
        public SseChunk next() {
            return chunks.get(read++);
        }

        @Override
        public void close() {
            go.countDown();
        }
    }
}
