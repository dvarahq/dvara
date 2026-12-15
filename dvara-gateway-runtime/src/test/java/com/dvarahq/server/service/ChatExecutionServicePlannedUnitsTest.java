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
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.filter.RequestPipeline;
import com.dvarahq.core.guardrail.StreamingResponseEnforcer;
import com.dvarahq.core.guardrail.TokenEstimator;
import com.dvarahq.core.metering.CallOutcomeListener;
import com.dvarahq.core.metering.TokenUsageRepository;
import com.dvarahq.core.metering.UsageUnits;
import com.dvarahq.core.metering.WorkspaceUsageListener;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.routing.PriorityAdmissionController;
import com.dvarahq.server.TestProviders;
import com.dvarahq.server.metrics.GatewayMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An image, speech, transcription or video call has no {@code max_tokens}, so its endpoint states the units it plans,
 * and the request filters find them on the filter context before the call is sent.
 */
class ChatExecutionServicePlannedUnitsTest {

    private final AtomicReference<Object> seenByTheFilters = new AtomicReference<>();

    private ChatExecutionService service() {
        RequestPipeline pipeline = mock(RequestPipeline.class);
        when(pipeline.preDispatch(any(), any())).thenAnswer(inv -> {
            FilterContext ctx = inv.getArgument(1);
            seenByTheFilters.set(ctx.getAttribute(UsageUnits.PLANNED_ATTRIBUTE));
            return inv.getArgument(0);
        });
        return new ChatExecutionService(
                mock(ProviderDispatcher.class), pipeline, TestProviders.of(mock(ResponseCache.class)),
                mock(TokenUsageRepository.class), TestProviders.of(mock(WorkspaceUsageListener.class)),
                TestProviders.of(mock(CostCalculationService.class)), TestProviders.of(mock(CostEstimator.class)),
                mock(PiiEnforcer.class), mock(RateLimiter.class),
                mock(StreamingResponseEnforcer.class), mock(AuditWriter.class),
                TestProviders.of(mock(PriorityAdmissionController.class)), mock(GatewayMetrics.class),
                mock(TokenEstimator.class), TestProviders.of(CallOutcomeListener.NOOP));
    }

    private static ChatRequest request() {
        return ChatRequest.builder().model("gpt-image-1").build();
    }

    @Test
    void thePlannedUnitsReachTheFiltersBeforeTheCallIsSent() {
        MockHttpServletRequest http = new MockHttpServletRequest();
        UsageUnits images = new UsageUnits(0, 2, "1024x1024", "high", null, 0, null, null, null, 0);
        ChatExecutionService.planUnits(http, images);

        ChatExecutionService.Prepared prep = service().prepare(request(), http, null, "t-1");

        assertThat((Object) seenByTheFilters.get()).isEqualTo(images);
        assertThat((Object) prep.ctx().getAttribute(UsageUnits.PLANNED_ATTRIBUTE)).isEqualTo(images);
    }

    @Test
    void aCallThatPlansNothingPutsNothingOnTheContext() {
        MockHttpServletRequest http = new MockHttpServletRequest();
        ChatExecutionService.planUnits(http, UsageUnits.NONE);
        ChatExecutionService.planUnits(http, null);

        service().prepare(request(), http, null, "t-1");

        assertThat((Object) http.getAttribute(UsageUnits.PLANNED_ATTRIBUTE)).isNull();
        assertThat((Object) seenByTheFilters.get()).isNull();
    }
}
