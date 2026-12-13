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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.ratelimit.RateLimitResult;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServerAlternativeFinder;
import com.dvarahq.gateway.core.mcp.McpToolCallRecord;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A rate-limited MCP call is listed in tool calls with decision DENY and status 429, as a call refused for its
 * size is, and says when to retry in a {@code Retry-After} header. Only a metric counted it before.
 */
class McpRateLimitRefusalRecordTest {

    private final RateLimiter limiter = mock(RateLimiter.class);
    private final McpServerAlternativeFinder finder = mock(McpServerAlternativeFinder.class);
    private final McpToolCallRepository toolCalls = mock(McpToolCallRepository.class);

    private McpRateLimitFilter filter() {
        when(finder.findAlternatives(any(), any(), anyList())).thenReturn(List.of());
        McpRateLimitFilter filter = new McpRateLimitFilter(limiter, finder);
        filter.setToolCallRepository(toolCalls);
        return filter;
    }

    private static McpRequest call(String agent) {
        return McpRequest.builder().workspaceId("ws-1").apiKeyId(agent).userId(agent).serverId("fs")
                .toolName("read").operation("tools/call").traceId("trace-" + agent).build();
    }

    @Test
    void theRefusedCallIsListedWithDenyAnd429() {
        when(limiter.checkLimit(anyString())).thenReturn(RateLimitResult.reject(17, "Rate limit exceeded"));

        McpResponse response = filter().filter(call("agent-a"), req -> {
            throw new AssertionError("a refused call went on");
        });

        assertThat(response.getHttpStatus()).isEqualTo(429);
        assertThat(response.getHeaders()).containsEntry("Retry-After", "17");
        ArgumentCaptor<McpToolCallRecord> row = ArgumentCaptor.forClass(McpToolCallRecord.class);
        verify(toolCalls).save(row.capture());
        assertThat(row.getValue().getPolicyDecision()).isEqualTo("DENY");
        assertThat(row.getValue().getHttpStatus()).isEqualTo(429);
        assertThat(row.getValue().getErrorCode()).isEqualTo("rate_limit_exceeded");
        assertThat(row.getValue().getToolName()).isEqualTo("read");
        assertThat(row.getValue().getTraceId()).isEqualTo("trace-agent-a");
    }

    @Test
    void anotherAgentsBucketIsUnaffected() {
        when(limiter.checkLimit(eq("mcp:ws-1:agent-a"))).thenReturn(RateLimitResult.reject(17, "spent"));
        when(limiter.checkLimit(eq("mcp:ws-1:agent-b"))).thenReturn(RateLimitResult.allow());

        McpResponse response = filter().filter(call("agent-b"),
                req -> McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build());

        assertThat(response.getHttpStatus()).isEqualTo(200);
        verify(toolCalls, never()).save(any());
    }
}
