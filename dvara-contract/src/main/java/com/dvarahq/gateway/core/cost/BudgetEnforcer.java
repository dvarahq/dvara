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
package com.dvarahq.gateway.core.cost;

/**
 * Budget enforcement interface. Checks whether a request from the given workspace/API key
 * is within budget constraints.
 *
 * <p>There is no default and no override. {@code AccumulatedSpendEnforcer} is the only
 * implementation — soft and hard limits, with spend caching and alert deduplication.
 *
 * <p>It used to be an interface in the open core with an always-allow implementation behind it,
 * which in the code is indistinguishable from a cap that was checked and not exceeded. The whole
 * feature lives on this side now; a build without it does not enforce budgets and does not pretend
 * to have tried.</p>
 */
public interface BudgetEnforcer {

    /**
     * Checks budget constraints for the given workspace and optional API key.
     *
     * @param workspaceId the workspace ID (nullable for anonymous requests)
     * @param apiKeyId the API key identifier (nullable for workspace-wide check)
     * @return the budget check result
     */
    BudgetCheckResult checkBudget(String workspaceId, String apiKeyId);

    /**
     * As {@link #checkBudget(String, String)}, with the request's tags, so a cap scoped to a tag value
     * applies too. The default ignores the tags: a caller with no request (MCP, batch, the
     * control plane) gets exactly the caps it got before.
     */
    default BudgetCheckResult checkBudget(String workspaceId, String apiKeyId, java.util.Map<String, String> tags) {
        return checkBudget(workspaceId, apiKeyId);
    }

    /**
     * Only the caps scoped to a tag value the call carries, for a plane whose calls add no spend of their own:
     * A2A hops are refused when a customer's or booking's cap is spent, and keep no workspace or key cap they did not
     * have before. The default allows: an enforcer that knows no tag caps has none to apply.
     */
    default BudgetCheckResult checkTagBudgets(String workspaceId, java.util.Map<String, String> tags) {
        return BudgetCheckResult.ALLOWED;
    }

    /**
     * This cap's own spend in its current period: its key's spend for a key-scoped cap, its
     * workspace's for a workspace cap. What a page showing one cap's usage needs —
     * {@link #checkBudget} reports the tightest cap that applies to a request, which for a key's cap
     * is often its workspace's. The default is that answer; the enforcer
     * overrides it with the cap's own.
     */
    default java.math.BigDecimal spendFor(BudgetCap cap) {
        BudgetCheckResult r = checkBudget(cap.getWorkspaceId(), cap.getApiKeyId());
        return r.currentSpend() != null ? r.currentSpend() : java.math.BigDecimal.ZERO;
    }
}