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
 * Whether a price row exists for a model on a given provider.
 *
 * <p>A cost estimate of {@code 0.0} means two different things: the model has no price row, or its row says it
 * costs nothing (a local model, a free tier). Cost-aware routing needs to tell them apart, or a provider priced at
 * $0 is treated as having no data and is never picked as the cheapest. The open {@code CostEstimator.hasPricing}
 * answers for a model across every provider, which is not the question a per-provider routing decision asks.
 */
public interface ProviderPricingLookup {

    /** Whether a price row in effect now matches this model on this provider. */
    boolean hasPricing(String model, String provider);
}
