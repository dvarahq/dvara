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


import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Pricing configuration for a model/provider combination.
 *
 * <p>The {@code model} field supports glob patterns (e.g. {@code gpt-4o*})
 * for matching multiple model variants with a single pricing entry.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModelPricing {

    private String id;
    private String model;
    private String provider;
    private BigDecimal inputPricePerMillion;
    private BigDecimal outputPricePerMillion;
    /**
     * Price per million input tokens read from the provider's prompt cache. Null means no separate
     * rate: those tokens are priced at {@link #inputPricePerMillion}, as they were before this field.
     */
    private BigDecimal cachedInputPricePerMillion;
    /** Price per million input tokens written to the prompt cache. Null: {@link #inputPricePerMillion}. */
    private BigDecimal cacheWritePricePerMillion;
    /** Price per million reasoning tokens. Null: {@link #outputPricePerMillion}, which is how providers bill them. */
    private BigDecimal reasoningPricePerMillion;
    private Instant effectiveDate;
    private Instant createdAt;
    private Instant updatedAt;
}