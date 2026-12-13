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
 * Provenance of a {@link BudgetCap} — who is allowed to mutate it.
 *
 * <ul>
 *   <li>{@link #PLATFORM} — created by an operator on the control
 *       plane ({@code /budgets}). Acts as the ceiling. The workspace
 *       pages show these read-only and refuse to edit/delete them.</li>
 *   <li>{@link #TENANT} — created by a workspace admin via the workspace pages
 *       ({@code /portal/budgets}). The workspace may freely edit/delete its
 *       own {@code TENANT} caps, but a workspace create/edit is rejected if
 *       its limit exceeds the effective platform ceiling.</li>
 * </ul>
 *
 * <p>Existing rows default to {@link #PLATFORM} (migration V29) so every
 * pre-existing cap is workspace-immutable — fail-safe.
 */
public enum BudgetCapManagedBy {
    PLATFORM,
    TENANT;

    /** Null-safe parse; unknown / null → {@link #PLATFORM} (fail-safe). */
    public static BudgetCapManagedBy fromString(String s) {
        if (s == null) return PLATFORM;
        try {
            return valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return PLATFORM;
        }
    }
}