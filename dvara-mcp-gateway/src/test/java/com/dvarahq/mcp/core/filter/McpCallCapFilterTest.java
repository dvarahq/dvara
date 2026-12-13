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

import com.dvarahq.gateway.core.mcp.McpCallCap;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The open side of the MCP cap seam: with no {@link McpCallCap} installed, the cap check refuses nothing and
 * counts nothing. An add-on that installs a cap is tested with it.
 */
class McpCallCapFilterTest {

    /** The paid cap refuses the 110,001st call of a month with no licence; the open default never does. */
    private static final int MORE_THAN_THE_CALL_BAND = 110_001;

    @Test
    void withNoCapInstalledEveryCallGoesOnPastTheCallBand() {
        McpCallCapFilter filter = new McpGatewayAutoConfiguration().mcpCallCapFilter(
                new StaticListableBeanFactory().getBeanProvider(McpCallCap.class));
        assertThat(filter.cap()).isSameAs(McpCallCap.NONE);

        AtomicInteger reachedChain = new AtomicInteger();
        McpFilterChain chain = request -> {
            reachedChain.incrementAndGet();
            return McpResponse.builder().httpStatus(200).build();
        };
        for (int i = 0; i < MORE_THAN_THE_CALL_BAND; i++) {
            McpResponse response = filter.filter(request("ws-" + (i % 3)), chain);
            assertThat(response.getHttpStatus()).isEqualTo(200);
        }
        assertThat(reachedChain).hasValue(MORE_THAN_THE_CALL_BAND);
    }

    @Test
    void aNullCapMeansNoCap() {
        assertThat(new McpCallCapFilter(null).cap()).isSameAs(McpCallCap.NONE);
    }

    @Test
    void anAnonymousCallGoesOnToo() {
        McpResponse ok = McpResponse.builder().httpStatus(200).build();
        assertThat(new McpCallCapFilter(McpCallCap.NONE).filter(request(null), r -> ok)).isSameAs(ok);
    }

    @Test
    void anInstalledCapIsAskedAndItsRefusalIsReturnedWithoutRunningTheChain() {
        McpResponse refusal = McpResponse.builder().httpStatus(402).errorCode("MCP_CAP_EXCEEDED").build();
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("cap", (McpCallCap) (workspaceId, serverId, call) -> refusal);
        McpCallCapFilter filter = new McpGatewayAutoConfiguration().mcpCallCapFilter(
                beans.getBeanProvider(McpCallCap.class));

        AtomicInteger reachedChain = new AtomicInteger();
        McpResponse response = filter.filter(request("ws"), request -> {
            reachedChain.incrementAndGet();
            return McpResponse.builder().httpStatus(200).build();
        });

        assertThat(response).isSameAs(refusal);
        assertThat(reachedChain).hasValue(0);
    }

    @Test
    void theCapRunsBeforeTheBudgetFilter() {
        assertThat(new McpCallCapFilter(null).order()).isEqualTo(440)
                .isLessThan(new McpBudgetFilter(null).order());
    }

    /** The paid cap is not on this module's class path, so nothing here can install it by accident. */
    @Test
    void thePaidCapIsNotInThisModule() {
        assertThatThrownBy(() -> Class.forName("com.dvarahq.mcp.core.filter.McpCapFilter"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    private static McpRequest request(String workspaceId) {
        return McpRequest.builder().workspaceId(workspaceId).apiKey("k").serverId("s1").build();
    }
}
