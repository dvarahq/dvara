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
 * Budget cap configuration scoped per workspace and/or API key.
 *
 * <p>Scoping rules:
 * <ul>
 *   <li>{@code workspaceId} null + {@code apiKeyId} null = global budget</li>
 *   <li>{@code workspaceId} set + {@code apiKeyId} null = workspace-wide budget</li>
 *   <li>{@code workspaceId} set + {@code apiKeyId} set = API key-specific budget</li>
 *   <li>{@code tagKey} and {@code tagValue} set = every call carrying that tag value, within the
 *       workspace, or everywhere when {@code workspaceId} is null. Never with a key.</li>
 *   <li>{@code tagKey} set and {@code tagValue} null = each value of that tag, capped separately: "every
 *       booking at $0.10". A value's spend is its own counter cell, created on its first call.</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BudgetCap {

    private String id;
    private String workspaceId;
    private String apiKeyId;
    /**
     * — the environment of the workspace this budget covers: the spend of that environment's API keys. Null
     * for the whole workspace.
     */
    private String environmentId;
    private String name;
    private BudgetPeriod period;
    private BigDecimal limitUsd;
    @Builder.Default
    private int softLimitPct = 80;
    @Builder.Default
    private boolean enabled = true;
    /**
     * Provenance — PLATFORM (an operator on the control plane) or TENANT
     * (workspace self-service). Defaults PLATFORM so older caps
     * are workspace-immutable. See {@link BudgetCapManagedBy}.
     */
    @Builder.Default
    private BudgetCapManagedBy managedBy = BudgetCapManagedBy.PLATFORM;
    private int version;
    /** With {@link #tagValue}: the cap covers calls whose tags carry this key and value. */
    private String tagKey;
    private String tagValue;
    private Instant createdAt;
    private Instant updatedAt;

    /** The spend-counter cell a tag cap's spend is kept in: in the key slot, so the counter reads it unchanged. */
    public static String tagCell(String tagKey, String tagValue) {
        return "tag:" + clean(tagKey) + "=" + clean(tagValue);
    }

    /** A cell key must not contain the bucket separator or any control character. */
    private static String clean(String v) {
        return v == null ? "" : v.replaceAll("\\p{Cntrl}", "_");
    }

    /** True when this cap is scoped to a tag (one value, or each value) rather than a workspace, key or the install. */
    public boolean tagScoped() {
        return tagKey != null;
    }

    /** Why this cap can't be saved as it is, or null: LIFETIME is for tag caps only. */
    public String invalidReason() {
        if (period == BudgetPeriod.LIFETIME && tagKey == null) {
            return "A lifetime budget never resets, so it is for a tag cap only (a booking, a conversation, an end user)";
        }
        return null;
    }

    /** True when this cap caps each value of its tag key separately. */
    public boolean perTagValue() {
        return tagKey != null && tagValue == null;
    }

    /**
     * Whether a tag cap covers a call from {@code workspaceId} carrying {@code tags}: the call has the
     * tag (at this value, for a one-value cap), and the cap is global or the call's workspace's own.
     */
    public boolean coversTags(String workspaceId, java.util.Map<String, String> tags) {
        if (!tagScoped() || tags == null) {
            return false;
        }
        String value = tags.get(tagKey);
        return value != null && (tagValue == null || tagValue.equals(value))
                && (this.workspaceId == null || this.workspaceId.equals(workspaceId));
    }

    /** The counter cell a call carrying {@code tags} counts in under this tag cap: its own value's. */
    public String cellFor(java.util.Map<String, String> tags) {
        return tagCell(tagKey, tagValue != null ? tagValue : tags.get(tagKey));
    }

    /**
     * This cap as it applies to one value: a per-value cap resolved to the value a call carries, so
     * its spend, audit and refusal read as a one-value cap's. The id stays the cap's own.
     */
    public BudgetCap forTagValue(String value) {
        return new BudgetCap(id, workspaceId, apiKeyId, environmentId, name, period, limitUsd, softLimitPct, enabled, managedBy,
                version, tagKey, value, createdAt, updatedAt);
    }
}
