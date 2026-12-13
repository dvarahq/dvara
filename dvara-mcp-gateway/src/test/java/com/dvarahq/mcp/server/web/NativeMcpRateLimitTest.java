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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.core.ratelimit.RateLimitResult;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerAlternativeFinder;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.filter.McpRateLimitFilter;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A rate-limited tool call on native {@code /mcp} says when to retry. The REST path's body had
 * {@code rate_limit.retry_after_seconds}; the native JSON-RPC error carried only {@code dvara_code} and
 * {@code http_status}, and no {@code Retry-After} header.
 */
class NativeMcpRateLimitTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    private McpGatewayService gateway;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        McpServerRepository repo = mock(McpServerRepository.class);
        gateway = mock(McpGatewayService.class);
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        when(repo.findByWorkspaceId("ws-1")).thenReturn(List.of(McpServer.builder().id("fs-row").serverId("fs")
                .workspaceId("ws-1").status(McpServerStatus.ACTIVE)
                .toolCatalog(List.of(McpToolDefinition.builder().name("read")
                        .inputSchema(Map.of("type", "object")).build()))
                .build()));
        handler = new DvaraNativeMcpHandler(repo, gateway, guardrail, JSON, mock(VirtualMcpResolver.class), "9.9.9");
    }

    /** The 429 the rate-limit filter gives once the caller's bucket is spent. */
    private static McpResponse limited(long retryAfter, List<String> alternatives) {
        RateLimiter limiter = mock(RateLimiter.class);
        when(limiter.checkLimit(anyString())).thenReturn(RateLimitResult.reject(retryAfter, "Rate limit exceeded"));
        McpServerAlternativeFinder finder = mock(McpServerAlternativeFinder.class);
        when(finder.findAlternatives(any(), any(), anyList())).thenReturn(alternatives);
        return new McpRateLimitFilter(limiter, finder).filter(McpRequest.builder().workspaceId("ws-1")
                .apiKeyId("k1").serverId("fs").toolName("read").operation("tools/call").build(), req -> {
                    throw new AssertionError("a refused call went on");
                });
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> callData(Map<String, String> headers) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(DvaraNativeMcpHandler.WORKSPACE_KEY, "ws-1");
        ctx.put(DvaraNativeMcpHandler.API_KEY_KEY, "gw_key");
        ctx.put(DvaraNativeMcpHandler.TRACE_KEY, "trace-1");
        if (headers != null) {
            ctx.put(DvaraNativeMcpHandler.RESPONSE_HEADERS_KEY, (BiConsumer<String, String>) headers::put);
        }
        JSONRPCResponse response = handler.handleRequest(McpTransportContext.create(ctx),
                new JSONRPCRequest(McpSchema.JSONRPC_VERSION, "tools/call", 1,
                        Map.of("name", "fs__read", "arguments", Map.of()))).block();
        assertThat(response.error()).as("refused").isNotNull();
        assertThat(response.error().code()).isEqualTo(-32003);
        return JSON.convertValue(response.error().data(), Map.class);
    }

    @Test
    void theErrorSaysWhenToRetryAndWhichLimitWasHit() {
        McpResponse refusal = limited(42, List.of());
        when(gateway.execute(any())).thenReturn(refusal);

        Map<String, Object> data = callData(new HashMap<>());

        assertThat(data).containsEntry("dvara_code", "rate_limit_exceeded")
                .containsEntry("http_status", 429)
                .containsEntry("retry_after_seconds", 42L)
                .containsEntry("limit_type", "requests_per_minute")
                .doesNotContainKey("alternative_servers");
    }

    @Test
    void theAnswerCarriesARetryAfterHeader() {
        McpResponse refusal = limited(42, List.of());
        when(gateway.execute(any())).thenReturn(refusal);
        Map<String, String> headers = new HashMap<>();

        callData(headers);

        assertThat(headers).containsEntry("Retry-After", "42");
    }

    @Test
    void alternativeServersAreListedAsOnTheRestPath() {
        McpResponse refusal = limited(5, List.of("fs-backup"));
        when(gateway.execute(any())).thenReturn(refusal);

        assertThat(callData(null)).containsEntry("alternative_servers", List.of("fs-backup"));
    }

    /** The servlet hands the handler a way to set a header on the HTTP answer, until the answer is committed. */
    @Test
    @SuppressWarnings("unchecked")
    void theTransportContextSetsAHeaderOnTheAnswer() {
        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest("POST", "/mcp");
        org.springframework.mock.web.MockHttpServletResponse answer =
                new org.springframework.mock.web.MockHttpServletResponse();
        request.setAttribute(com.dvarahq.mcp.server.config.NativeMcpServerConfiguration.RESPONSE_ATTR, answer);

        McpTransportContext context =
                com.dvarahq.mcp.server.config.NativeMcpServerConfiguration.transportContext(request, null);
        ((BiConsumer<String, String>) context.get(DvaraNativeMcpHandler.RESPONSE_HEADERS_KEY)).accept("Retry-After", "9");

        assertThat(answer.getHeader("Retry-After")).isEqualTo("9");
    }
}
