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
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * MCP filter (order 450) that enforces budget caps before policy evaluation.
 * Stores {@link BudgetCheckResult} on the {@link McpRequest#getBudgetResult()} field
 * for downstream access by the controller. With no {@link BudgetEnforcer}, as on a gateway that runs alone with
 * no budget source, there is no cap to enforce and every call passes.
 */
public class McpBudgetFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpBudgetFilter.class);

    private final BudgetEnforcer budgetEnforcer;

    /** @param budgetEnforcer the caps to enforce, or {@code null} when there are none */
    public McpBudgetFilter(BudgetEnforcer budgetEnforcer) {
        this.budgetEnforcer = budgetEnforcer;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        if (budgetEnforcer == null) {
            return chain.doFilter(request);
        }
        String workspaceId = request.getWorkspaceId();
        // The key's ID. checkBudget's second argument is an apiKeyId — it reaches
        // findEnabledByApiKeyId, and budget caps store the id — so passing the raw key here matched
        // no cap at all and every per-key budget was silently unenforced on this plane. Workspace
        // and global caps were unaffected: they never look at the key.
        String apiKeyId = request.getApiKeyId();

        // With the call's tags (its end user as `user`, its session), so a cap on one customer, booking or
        // conversation stops its tool calls too, as it stops its model calls. With none, exactly the check as before.
        java.util.Map<String, String> tags = request.recordedTags();
        BudgetCheckResult result = tags != null
                ? budgetEnforcer.checkBudget(workspaceId, apiKeyId, tags)
                : budgetEnforcer.checkBudget(workspaceId, apiKeyId);

        if (!result.allowed()) {
            log.info("MCP request denied by budget cap: server={}, workspace={}, budget={}",
                    request.getServerId(), workspaceId, result.budgetId());
            return McpResponse.builder()
                    .httpStatus(402)
                    .errorCode("BUDGET_CAP_HARD")
                    .errorMessage(result.message() != null ? result.message() : "Budget exhausted")
                    .body(Map.of("error", Map.of(
                            "message", result.message() != null ? result.message() : "Budget exhausted",
                            "type", "budget_exceeded",
                            "code", "budget_cap_hard")))
                    .build();
        }

        // Store for downstream controller access via request field
        request.setBudgetResult(result);
        return chain.doFilter(request);
    }

    @Override
    public int order() {
        return 450;
    }
}
