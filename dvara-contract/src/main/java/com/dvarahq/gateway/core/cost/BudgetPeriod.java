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
 * Budget period for cap enforcement. Period boundaries are computed on the fly
 * by {@link BudgetPeriodCalculator} — no explicit reset needed.
 */
public enum BudgetPeriod {

    DAILY,
    WEEKLY,
    MONTHLY,
    /**
     * Never resets: everything since the cap was created. For tag caps only, where a booking or a
     * conversation spans days and a daily or monthly window would reset in the middle of it.
     */
    LIFETIME;

    /**
     * Case-insensitive lookup. Returns {@code MONTHLY} for null or unknown values.
     */
    public static BudgetPeriod fromString(String value) {
        if (value == null || value.isBlank()) {
            return MONTHLY;
        }
        try {
            return valueOf(value.toUpperCase());
        } catch (IllegalArgumentException e) {
            return MONTHLY;
        }
    }
}