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
package com.dvarahq.core.cost;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * Per-request cost record attributed to workspace, API key, model, and provider.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CostRecord {

    private String id;
    private String workspaceId;

    /**
     * The API key's <b>opaque id</b>, not the key and not a prefix of it: the same value the usage
     * row carries, which is what lets cost and volume be joined for one key.
     */
    private String apiKey;
    private String model;
    private String provider;
    private int inputTokens;
    private int outputTokens;
    private BigDecimal inputCost;
    private BigDecimal outputCost;
    private BigDecimal totalCost;
    @Builder.Default
    private String currency = "USD";
    private String pricingId;
    private Map<String, String> tags;
    private Instant timestamp;

    /**
     * The part of {@code inputTokens} read from the provider's prompt cache. Part of the input
     * count, never added to it; zero when the upstream reported none.
     */
    private int cachedInputTokens;
    /** The part of {@code inputTokens} written to the provider's prompt cache. */
    private int cacheWriteTokens;
    /** The part of {@code outputTokens} the model spent reasoning. */
    private int reasoningTokens;

    /**
     * Whether the token counts this was priced from were estimated by the gateway (a stream whose upstream sent no
     * usage block) rather than reported by the provider: the same flag the usage row carries. A primitive, as every
     * flag a record carries between processes is: a null on the wire can cost a whole batch.
     */
    private boolean estimated;

    /**
     * The API the call came in on, as {@link com.dvarahq.core.metering.Doorway#wireName()}: the same value the usage
     * row carries, so spend can be read per API. Null on a record written before the gateway recorded it.
     */
    private String doorway;
    /**
     * What the call consumed that is not counted in tokens, such as images or seconds of audio: the same units the
     * usage row carries, priced into this record's cost. Null on a record of tokens alone, and on one written before
     * the gateway recorded units. Left out of the JSON when null, so a row of tokens alone is written as before.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private com.dvarahq.core.metering.UsageUnits units;

    /** A record with no cache or reasoning breakdown. */
    public CostRecord(String id, String workspaceId, String apiKey, String model, String provider,
                      int inputTokens, int outputTokens, BigDecimal inputCost, BigDecimal outputCost,
                      BigDecimal totalCost, String currency, String pricingId, Map<String, String> tags,
                      Instant timestamp) {
        this(id, workspaceId, apiKey, model, provider, inputTokens, outputTokens, inputCost, outputCost,
                totalCost, currency, pricingId, tags, timestamp, 0, 0, 0, false, null, null);
    }

    /** A record with the cache and reasoning breakdown and no doorway. */
    public CostRecord(String id, String workspaceId, String apiKey, String model, String provider,
                      int inputTokens, int outputTokens, BigDecimal inputCost, BigDecimal outputCost,
                      BigDecimal totalCost, String currency, String pricingId, Map<String, String> tags,
                      Instant timestamp, int cachedInputTokens, int cacheWriteTokens, int reasoningTokens,
                      boolean estimated) {
        this(id, workspaceId, apiKey, model, provider, inputTokens, outputTokens, inputCost, outputCost,
                totalCost, currency, pricingId, tags, timestamp, cachedInputTokens, cacheWriteTokens, reasoningTokens,
                estimated, null, null);
    }

    /** A record with the cache and reasoning breakdown and its doorway, and no other units. */
    public CostRecord(String id, String workspaceId, String apiKey, String model, String provider,
                      int inputTokens, int outputTokens, BigDecimal inputCost, BigDecimal outputCost,
                      BigDecimal totalCost, String currency, String pricingId, Map<String, String> tags,
                      Instant timestamp, int cachedInputTokens, int cacheWriteTokens, int reasoningTokens,
                      boolean estimated, String doorway) {
        this(id, workspaceId, apiKey, model, provider, inputTokens, outputTokens, inputCost, outputCost,
                totalCost, currency, pricingId, tags, timestamp, cachedInputTokens, cacheWriteTokens, reasoningTokens,
                estimated, doorway, null);
    }
}