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
package com.dvarahq.server.service;

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.cache.ResponseCache;
import com.dvarahq.core.cost.CostCalculationService;
import com.dvarahq.core.cost.CostEstimator;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.filter.ChatFilter;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.filter.RequestPipeline;
import com.dvarahq.core.guardrail.StreamingResponseEnforcer;
import com.dvarahq.core.guardrail.TokenEstimator;
import com.dvarahq.core.metering.CallOutcomeListener;
import com.dvarahq.core.metering.TokenUsageRepository;
import com.dvarahq.core.metering.WorkspaceUsageListener;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.routing.PriorityAdmissionController;
import com.dvarahq.server.TestProviders;
import com.dvarahq.server.metrics.GatewayMetrics;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** A transcript runs through the same output checks as a chat answer: what they redact, the caller never sees. */
class TranscriptOutputChecksTest {

    private static ChatExecutionService service(ChatFilter... filters) {
        return new ChatExecutionService(
                mock(ProviderDispatcher.class), new RequestPipeline(List.of(filters)),
                TestProviders.of(mock(ResponseCache.class)), mock(TokenUsageRepository.class),
                TestProviders.of(mock(WorkspaceUsageListener.class)), TestProviders.of(mock(CostCalculationService.class)),
                TestProviders.of(mock(CostEstimator.class)), mock(PiiEnforcer.class), mock(RateLimiter.class),
                mock(StreamingResponseEnforcer.class), mock(AuditWriter.class),
                TestProviders.of(mock(PriorityAdmissionController.class)), mock(GatewayMetrics.class),
                mock(TokenEstimator.class), TestProviders.of(CallOutcomeListener.NOOP));
    }

    private static final ChatRequest GOVERNED = ChatRequest.builder()
            .model("whisper-1").messages(List.of(MultimodalMessage.user(""))).build();

    /** Stands in for the PII output filter: it masks an email address in an answer. */
    private static final class RedactsEmail implements ChatFilter {
        final AtomicReference<ChatResponse> seen = new AtomicReference<>();

        @Override
        public int order() {
            return 0;
        }

        @Override
        public ChatResponse postDispatch(ChatRequest request, ChatResponse response, FilterContext ctx) {
            seen.set(response);
            String text = response.getChoices().getFirst().getMessage().textContent();
            return response.toBuilder().choices(List.of(ChatResponse.Choice.builder()
                    .index(0)
                    .message(MultimodalMessage.assistant(text.replaceAll("\\S+@\\S+\\.\\w+", "[EMAIL]")))
                    .finishReason("stop")
                    .build())).build();
        }
    }

    @Test
    void theTranscriptGoesThroughTheOutputChecks_asAnAnswerFromTheModel() {
        RedactsEmail filter = new RedactsEmail();

        String out = service(filter).governOutputText(GOVERNED, "Write to ana@example.com today.",
                FilterContext.builder().build());

        assertThat(out).isEqualTo("Write to [EMAIL] today.");
        assertThat(filter.seen.get().getModel()).isEqualTo("whisper-1");
        assertThat(filter.seen.get().getChoices().getFirst().getMessage().getRole()).isEqualTo("assistant");
    }

    @Test
    void aCheckThatRefusesTheTranscript_refusesTheCall() {
        ChatFilter refuses = new ChatFilter() {
            @Override
            public int order() {
                return 0;
            }

            @Override
            public ChatResponse postDispatch(ChatRequest request, ChatResponse response, FilterContext ctx) {
                throw new GatewayException("GUARDRAIL_BLOCKED", "the answer is blocked");
            }
        };

        assertThatThrownBy(() -> service(refuses).governOutputText(GOVERNED, "anything",
                FilterContext.builder().build()))
                .isInstanceOf(GatewayException.class);
    }

    @Test
    void anEmptyTranscriptIsReturnedAsItIs() {
        RedactsEmail filter = new RedactsEmail();
        assertThat(service(filter).governOutputText(GOVERNED, "", FilterContext.builder().build())).isEmpty();
        assertThat(filter.seen.get()).isNull();
    }
}
