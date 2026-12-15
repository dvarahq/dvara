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
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.ratelimit.ConcurrentStreamLimiter;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.routing.PriorityAdmissionController;
import com.dvarahq.server.TestApiKey;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.service.StreamSlots;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A workspace that already has its most streams open is refused a new one with a 429 on every streaming doorway,
 * before the provider is asked; a stream that ends gives its slot back.
 */
@WebMvcTest({ChatCompletionController.class, ResponsesController.class, MessagesController.class,
        GeminiController.class})
@Import({TestMetricsConfig.class, StreamLimitTest.Slots.class})
class StreamLimitTest {

    @Autowired MockMvc mockMvc;
    @Autowired ConcurrentStreamLimiter limiter;
    @Autowired MeterRegistry registry;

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

    /** Slots taken by the test, standing in for streams already open. */
    private final List<ConcurrentStreamLimiter.Permit> held = new ArrayList<>();

    @TestConfiguration
    static class Slots {
        @Bean
        ConcurrentStreamLimiter concurrentStreamLimiter() {
            return new StreamSlotsTestLimiter();
        }

        @Bean
        StreamSlots streamSlots(ConcurrentStreamLimiter limiter, MeterRegistry registry) {
            return new StreamSlots(limiter, null, registry, 2, 30_000);
        }
    }

    @BeforeEach
    void setUp() {
        when(responseCache.get(any())).thenReturn(Optional.empty());
        when(requestPipeline.preDispatch(any(ChatRequest.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(requestPipeline.postDispatch(any(ChatRequest.class), any(ChatResponse.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(1));
        when(streamingResponseEnforcer.wrap(any(), any(), any())).thenAnswer(i -> i.getArgument(0));
        when(dispatcher.streamChat(any())).thenAnswer(i -> new StreamStopCheckTest.Upstream());
    }

    @AfterEach
    void giveBack() {
        held.forEach(ConcurrentStreamLimiter.Permit::release);
    }

    private void fillTheWorkspace() {
        held.add(limiter.tryAcquire(TestApiKey.WORKSPACE, 2).orElseThrow());
        held.add(limiter.tryAcquire(TestApiKey.WORKSPACE, 2).orElseThrow());
    }

    @Test
    void chatCompletions_overTheLimit_is429_andTheProviderIsNotAsked() throws Exception {
        fillTheWorkspace();

        mockMvc.perform(post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"model": "gpt-4o", "stream": true, "messages": [{"role": "user", "content": "Hi"}]}
                        """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("stream_limit_exceeded"))
                .andExpect(jsonPath("$.error.type").value("rate_limit_error"))
                .andExpect(jsonPath("$.error.max_concurrent_streams").value(2));

        verify(dispatcher, never()).streamChat(any());
        assertThat(registry.counter("gateway_streams_rejected_total",
                "workspace", TestApiKey.WORKSPACE, "reason", "concurrent_limit").count()).isPositive();
    }

    @Test
    void responses_overTheLimit_is429() throws Exception {
        fillTheWorkspace();

        mockMvc.perform(post("/v1/responses").contentType(MediaType.APPLICATION_JSON).content("""
                        {"model": "gpt-4o", "stream": true, "input": "Hi"}
                        """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("stream_limit_exceeded"));
        verify(dispatcher, never()).streamChat(any());
    }

    @Test
    void messages_overTheLimit_is429_inTheMessagesShape() throws Exception {
        fillTheWorkspace();

        mockMvc.perform(post("/v1/messages").header("anthropic-version", "2023-06-01")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"model": "gpt-4o", "max_tokens": 100, "stream": true,
                         "messages": [{"role": "user", "content": "Hi"}]}
                        """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.type").value("error"))
                .andExpect(jsonPath("$.error.type").value("rate_limit_error"));
        verify(dispatcher, never()).streamChat(any());
    }

    @Test
    void gemini_overTheLimit_is429() throws Exception {
        fillTheWorkspace();

        mockMvc.perform(post("/v1/gemini/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"contents": [{"role": "user", "parts": [{"text": "Hi"}]}]}
                        """))
                .andExpect(status().isTooManyRequests());
        verify(dispatcher, never()).streamChat(any());
    }

    @Test
    void aStreamThatEnds_givesItsSlotBack() throws Exception {
        MvcResult started = mockMvc.perform(post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                        {"model": "gpt-4o", "stream": true, "messages": [{"role": "user", "content": "Hi"}]}
                        """))
                .andExpect(request().asyncStarted())
                .andReturn();
        String body = mockMvc.perform(asyncDispatch(started)).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("[DONE]");

        long deadline = System.nanoTime() + 5_000_000_000L;
        while (limiter.openStreams(TestApiKey.WORKSPACE) > 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(limiter.openStreams(TestApiKey.WORKSPACE)).isZero();
        assertThat(registry.counter("gateway_streams_closed_total",
                "workspace", TestApiKey.WORKSPACE, "reason", "completed").count()).isPositive();
    }

    @Test
    void aRequestRefusedBeforeItsStreamStarts_givesItsSlotBack() throws Exception {
        when(requestPipeline.preDispatch(any(ChatRequest.class), any(FilterContext.class)))
                .thenThrow(new com.dvarahq.core.exception.GatewayException("POLICY_DENIED", "no"));

        mockMvc.perform(post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"model": "gpt-4o", "stream": true, "messages": [{"role": "user", "content": "Hi"}]}
                        """))
                .andExpect(status().isForbidden());

        assertThat(limiter.openStreams(TestApiKey.WORKSPACE)).isZero();
    }

    /** The counting limiter of the unit test, as a bean. */
    static final class StreamSlotsTestLimiter implements ConcurrentStreamLimiter {
        private final java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> open =
                new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public Optional<Permit> tryAcquire(String workspaceId, int limit) {
            var count = open.computeIfAbsent(workspaceId, id -> new java.util.concurrent.atomic.AtomicInteger());
            synchronized (count) {
                if (limit > 0 && count.get() >= limit) {
                    return Optional.empty();
                }
                count.incrementAndGet();
            }
            var released = new java.util.concurrent.atomic.AtomicBoolean();
            return Optional.of(() -> {
                if (released.compareAndSet(false, true)) {
                    count.decrementAndGet();
                }
            });
        }

        @Override
        public int openStreams(String workspaceId) {
            var count = open.get(workspaceId);
            return count == null ? 0 : count.get();
        }
    }
}
