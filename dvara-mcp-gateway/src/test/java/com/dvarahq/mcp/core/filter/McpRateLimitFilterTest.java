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

import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServerAlternativeFinder;
import com.dvarahq.core.ratelimit.RateLimitResult;
import com.dvarahq.core.ratelimit.RateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class McpRateLimitFilterTest {

    private RateLimiter rateLimiter;
    private McpServerAlternativeFinder alternativeFinder;
    private McpRateLimitFilter filter;
    private McpFilterChain chain;

    @BeforeEach
    void setUp() {
        rateLimiter = mock(RateLimiter.class);
        alternativeFinder = mock(McpServerAlternativeFinder.class);
        filter = new McpRateLimitFilter(rateLimiter, alternativeFinder);
        chain = mock(McpFilterChain.class);
    }

    @Test
    void allowed_passesThrough() {
        McpRequest request = McpRequest.builder().workspaceId("t1").apiKey("key1").serverId("s1").build();
        McpResponse expected = McpResponse.builder().httpStatus(200).build();

        when(rateLimiter.checkLimit(anyString())).thenReturn(RateLimitResult.allow());
        when(chain.doFilter(request)).thenReturn(expected);

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        verify(chain).doFilter(request);
        verifyNoInteractions(alternativeFinder);
    }

    @Test
    void rejected_returns429WithRichBody() {
        McpRequest request = McpRequest.builder()
                .workspaceId("t1").apiKey("key1").serverId("slow-server").build();

        when(rateLimiter.checkLimit(anyString()))
                .thenReturn(RateLimitResult.reject(30, "Rate limit exceeded for workspace"));
        when(alternativeFinder.findAlternatives(anyString(), anyString(), anyList()))
                .thenReturn(List.of("fast-server", "backup-server"));

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(429);
        assertThat(response.getErrorCode()).isEqualTo("rate_limit_exceeded");

        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
        assertThat(error.get("code")).isEqualTo("rate_limit_exceeded");
        assertThat(error.get("type")).isEqualTo("rate_limit_error");

        @SuppressWarnings("unchecked")
        Map<String, Object> rateLimitInfo = (Map<String, Object>) error.get("rate_limit");
        assertThat(rateLimitInfo.get("limited_resource")).isEqualTo("slow-server");
        assertThat(rateLimitInfo.get("retry_after_seconds")).isEqualTo(30L);

        @SuppressWarnings("unchecked")
        List<String> alternatives = (List<String>) rateLimitInfo.get("alternative_servers");
        assertThat(alternatives).containsExactly("fast-server", "backup-server");

        verify(chain, never()).doFilter(any());
    }

    @Test
    void rejected_noAlternatives_omitsField() {
        McpRequest request = McpRequest.builder()
                .workspaceId("t1").apiKey("key1").serverId("s1").build();

        when(rateLimiter.checkLimit(anyString()))
                .thenReturn(RateLimitResult.reject(5, "Rate limit exceeded"));
        when(alternativeFinder.findAlternatives(anyString(), anyString(), anyList()))
                .thenReturn(List.of());

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(429);

        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
        @SuppressWarnings("unchecked")
        Map<String, Object> rateLimitInfo = (Map<String, Object>) error.get("rate_limit");
        assertThat(rateLimitInfo).doesNotContainKey("alternative_servers");
    }

    @Test
    void nullResult_passesThrough() {
        McpRequest request = McpRequest.builder().workspaceId("t1").apiKey("key1").serverId("s1").build();
        McpResponse expected = McpResponse.builder().httpStatus(200).build();

        when(rateLimiter.checkLimit(anyString())).thenReturn(null);
        when(chain.doFilter(request)).thenReturn(expected);

        McpResponse response = filter.filter(request, chain);
        assertThat(response.getHttpStatus()).isEqualTo(200);
    }

    @Test
    void order_is200() {
        assertThat(filter.order()).isEqualTo(200);
    }

    @Test
    void theBucketIsNamedByTheKeyIdAndNeverHoldsTheKeyItself() {
        // The bucket name is a key in the limiter's store — the embedded cluster, or
        // Valkey/Redis where a shared cache is configured — so naming it after the raw key put a
        // live credential there as a plain map key.
        McpRequest request = McpRequest.builder()
                .workspaceId("t1")
                .apiKey("dvara_sk_live_supersecretvalue")
                .apiKeyId("key-1")
                .serverId("s1")
                .build();
        when(rateLimiter.checkLimit(anyString())).thenReturn(RateLimitResult.allow());

        filter.filter(request, chain);

        org.mockito.ArgumentCaptor<String> keyCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(rateLimiter).checkLimit(keyCaptor.capture());

        assertThat(keyCaptor.getValue()).isEqualTo("mcp:t1:key-1");
        assertThat(keyCaptor.getValue()).doesNotContain("dvara_sk_live_supersecretvalue");
    }

    @Test
    void anOAuthCaller_getsABucketPerIssuerAndSubject_notTheSharedAnonymousOne() {
        when(rateLimiter.checkLimit(anyString())).thenReturn(RateLimitResult.allow());
        org.mockito.ArgumentCaptor<String> keys = org.mockito.ArgumentCaptor.forClass(String.class);

        filter.filter(McpRequest.builder().workspaceId("t1").serverId("s1").userId("alice")
                .authMethod("oauth").authIssuer("https://as-a.example.com").build(), chain);
        filter.filter(McpRequest.builder().workspaceId("t1").serverId("s1").userId("alice")
                .authMethod("oauth").authIssuer("https://as-b.example.com").build(), chain);
        verify(rateLimiter, times(2)).checkLimit(keys.capture());

        assertThat(keys.getAllValues().get(0)).startsWith("mcp:t1:oauth:").doesNotContain("alice");
        assertThat(keys.getAllValues().get(0)).isNotEqualTo(keys.getAllValues().get(1));
    }
}
