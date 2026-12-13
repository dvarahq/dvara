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

import com.dvarahq.gateway.core.cost.BudgetCheckResult;
import com.dvarahq.gateway.core.cost.BudgetEnforcer;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The filter had no test, and the argument it was getting wrong is the one nothing would notice:
 * a budget that does not match simply allows the request.
 */
class McpBudgetFilterTest {

    private BudgetEnforcer budgetEnforcer;
    private McpBudgetFilter filter;
    private McpFilterChain chain;

    @BeforeEach
    void setUp() {
        budgetEnforcer = mock(BudgetEnforcer.class);
        filter = new McpBudgetFilter(budgetEnforcer);
        chain = req -> McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
    }

    @Test
    @DisplayName("the budget lookup gets the key's id, which is what budget caps are keyed on")
    void budgetIsCheckedAgainstTheKeyIdNotTheKeyItself() {
        // checkBudget's second argument reaches findEnabledByApiKeyId, and a budget cap stores the
        // id. Passing the raw key matched no cap, so a per-API-key budget was never enforced on this
        // plane at all — silently, because an unmatched budget allows.
        when(budgetEnforcer.checkBudget(any(), any())).thenReturn(BudgetCheckResult.ALLOWED);

        McpRequest request = McpRequest.builder()
                .workspaceId("t1")
                .apiKey("dvara_sk_live_supersecretvalue")
                .apiKeyId("key-1")
                .serverId("s1")
                .build();

        filter.filter(request, chain);

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(budgetEnforcer).checkBudget(any(), keyCaptor.capture());

        assertThat(keyCaptor.getValue()).isEqualTo("key-1");
        assertThat(keyCaptor.getValue()).isNotEqualTo("dvara_sk_live_supersecretvalue");
    }

    @Test
    @DisplayName("a workspace over its hard cap is refused, and the result is left for the controller")
    void aHardCapRefusesTheRequest() {
        when(budgetEnforcer.checkBudget(any(), any()))
                .thenReturn(BudgetCheckResult.hardLimitBreached(
                        "b-1", "Budget exhausted", new BigDecimal("10.00"), new BigDecimal("5.00")));

        McpRequest request = McpRequest.builder()
                .workspaceId("t1").apiKeyId("key-1").serverId("s1").build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(402);
        assertThat(response.getErrorCode()).isEqualTo("BUDGET_CAP_HARD");
    }
}
