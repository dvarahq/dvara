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
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The open side of the alternative-servers add-on: without mcp-gateway-alternatives the MCP plane still
 * refuses a rate-limited call with its 429, and the 429 names no alternative server. The plane registers no finder.
 * The paid side, the module present, is {@code McpServerAlternativesAddOnTest} in mcp-gateway-alternatives.
 */
class McpServerAlternativesAbsentTest {

    @Test
    void thePlaneRegistersNoFinderAndTheFinderIsNotOnItsClassPath() {
        assertThat(Arrays.stream(McpGatewayAutoConfiguration.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Bean.class)).map(Method::getName))
                .noneMatch(n -> n.contains("AlternativeFinder"));
        assertThatThrownBy(() -> Class.forName("com.dvarahq.mcp.core.DefaultMcpServerAlternativeFinder"))
                .as("the finder is the add-on's, not on the plane's class path")
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void withNoFinderALimitedCallIsRefusedAndNamesNoAlternative() {
        RateLimiter limiter = mock(RateLimiter.class);
        when(limiter.checkLimit(anyString())).thenReturn(RateLimitResult.reject(30, "Rate limit exceeded"));
        McpFilter filter = new McpRateLimitFilter(limiter, null);

        McpResponse response = filter.filter(McpRequest.builder().workspaceId("ws").serverId("srv")
                .toolName("search").build(), r -> McpResponse.builder().httpStatus(200).build());

        assertThat(response.getHttpStatus()).isEqualTo(429);
        Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
        assertThat((Map<String, Object>) error.get("rate_limit")).doesNotContainKey("alternative_servers")
                .containsEntry("server_id", "srv");
    }
}
