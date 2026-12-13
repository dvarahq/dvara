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

import java.math.BigDecimal;

/**
 * Result of a budget enforcement check.
 *
 * @param allowed          whether the request is allowed to proceed
 * @param softLimitBreached whether the soft limit threshold has been crossed
 * @param budgetId         the budget cap ID that triggered (null if allowed with no breach)
 * @param message          human-readable message
 * @param currentSpend     current spend in the budget period
 * @param limitUsd         the budget limit in USD
 */
public record BudgetCheckResult(
        boolean allowed,
        boolean softLimitBreached,
        String budgetId,
        String message,
        BigDecimal currentSpend,
        BigDecimal limitUsd
) {

    /** No budget constraints — request is allowed. */
    public static final BudgetCheckResult ALLOWED =
            new BudgetCheckResult(true, false, null, null, null, null);

    /** Allowed with budget info populated (no breach). */
    public static BudgetCheckResult allowedWithBudget(String budgetId,
                                                       BigDecimal currentSpend, BigDecimal limitUsd) {
        return new BudgetCheckResult(true, false, budgetId, null, currentSpend, limitUsd);
    }

    /** Soft limit breached — request is allowed but an alert should be fired. */
    public static BudgetCheckResult softLimitBreached(String budgetId, String message,
                                                       BigDecimal currentSpend, BigDecimal limitUsd) {
        return new BudgetCheckResult(true, true, budgetId, message, currentSpend, limitUsd);
    }

    /** Hard limit breached — request is blocked. */
    public static BudgetCheckResult hardLimitBreached(String budgetId, String message,
                                                       BigDecimal currentSpend, BigDecimal limitUsd) {
        return new BudgetCheckResult(false, false, budgetId, message, currentSpend, limitUsd);
    }

    /** Whether a budget is configured (limitUsd is non-null). */
    public boolean hasBudget() {
        return limitUsd != null;
    }

    /** Remaining budget in USD, or null if no budget configured. */
    public BigDecimal remainingUsd() {
        if (limitUsd == null || currentSpend == null) return null;
        BigDecimal remaining = limitUsd.subtract(currentSpend);
        return remaining.compareTo(BigDecimal.ZERO) < 0 ? BigDecimal.ZERO : remaining;
    }

    /** Remaining budget as a percentage (0–100), or -1 if no budget configured. */
    public int remainingPct() {
        if (limitUsd == null || currentSpend == null || limitUsd.compareTo(BigDecimal.ZERO) == 0) return -1;
        BigDecimal remaining = limitUsd.subtract(currentSpend);
        if (remaining.compareTo(BigDecimal.ZERO) <= 0) return 0;
        return remaining.multiply(BigDecimal.valueOf(100))
                .divide(limitUsd, 0, java.math.RoundingMode.HALF_UP)
                .intValue();
    }

    /** Budget utilization as a percentage (0–100), or -1 if no budget configured. */
    public int utilizationPct() {
        if (limitUsd == null || currentSpend == null || limitUsd.compareTo(BigDecimal.ZERO) == 0) return -1;
        return currentSpend.multiply(BigDecimal.valueOf(100))
                .divide(limitUsd, 0, java.math.RoundingMode.HALF_UP)
                .intValue();
    }
}