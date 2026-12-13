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

import com.dvarahq.core.cost.CostEstimator;

/**
 * A cost estimator that can also answer the budget question: how much does this money buy?
 *
 * <p>{@code estimateTokensForBudget} was a default method on the open {@link CostEstimator},
 * returning {@code 0}. Nothing open called it and nothing open implemented it — the only caller and
 * the only implementation were both commercial, so an open build carried a budget method on a
 * general interface for a feature it does not have.
 *
 * <p>Named for what it adds rather than for who implements it, and separate from {@code CostEstimator}
 * so a build with pricing but no budgets is still a perfectly good estimator.
 */
public interface BudgetAwareCostEstimator extends CostEstimator {

    /**
     * How many tokens the remaining budget buys for the model.
     *
     * @return {@code 0} when the model has no pricing row, or the remaining amount is not positive
     */
    int estimateTokensForBudget(String model, double remainingUsd);
}
