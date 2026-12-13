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


import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;

/**
 * Computes budget period boundaries in the installation's budget time zone ({@link BudgetTimeZone},
 * UTC unless set).
 *
 * <p>Static utility — no Spring dependencies. Safe for use in dvara-gateway-core
 * so both default controllers and budget enforcement can use it.</p>
 */
public final class BudgetPeriodCalculator {

    /** Where a LIFETIME period "ends": never, in a form every store and JSON reader takes. */
    public static final Instant LIFETIME_END = Instant.parse("9999-12-31T00:00:00Z");

    private BudgetPeriodCalculator() {
    }

    /** The start of the cap's current period; a LIFETIME cap's is its creation. */
    public static Instant periodStart(BudgetCap cap, Instant now) {
        if (cap.getPeriod() == BudgetPeriod.LIFETIME) {
            return cap.getCreatedAt() != null ? cap.getCreatedAt() : Instant.EPOCH;
        }
        return periodStart(cap.getPeriod(), now);
    }

    /** The exclusive end of the cap's current period; a LIFETIME cap's never comes. */
    public static Instant periodEnd(BudgetCap cap, Instant now) {
        return periodEnd(cap.getPeriod(), now);
    }

    /**
     * Returns the inclusive start of the current period containing {@code now}.
     *
     * <ul>
     *   <li>DAILY — midnight in the budget time zone today</li>
     *   <li>WEEKLY — Monday midnight in the budget time zone of the current week</li>
     *   <li>MONTHLY — 1st of the month midnight in the budget time zone</li>
     * </ul>
     */
    public static Instant periodStart(BudgetPeriod period, Instant now) {
        if (period == BudgetPeriod.LIFETIME) {
            return Instant.EPOCH;   // no cap to date it from; periodStart(cap, now) uses the cap's creation
        }
        ZoneId zone = BudgetTimeZone.zone();
        ZonedDateTime local = now.atZone(zone);
        ZonedDateTime start = switch (period) {
            case DAILY -> local.toLocalDate().atStartOfDay(zone);
            case WEEKLY -> local.toLocalDate()
                    .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .atStartOfDay(zone);
            case MONTHLY -> local.toLocalDate()
                    .withDayOfMonth(1)
                    .atStartOfDay(zone);
            case LIFETIME -> throw new IllegalStateException("returned above");
        };
        return start.toInstant();
    }

    /**
     * Returns the exclusive end of the current period containing {@code now}.
     *
     * <ul>
     *   <li>DAILY — midnight in the budget time zone tomorrow</li>
     *   <li>WEEKLY — next Monday midnight in the budget time zone</li>
     *   <li>MONTHLY — 1st of next month midnight in the budget time zone</li>
     * </ul>
     */
    public static Instant periodEnd(BudgetPeriod period, Instant now) {
        if (period == BudgetPeriod.LIFETIME) {
            return LIFETIME_END;
        }
        ZoneId zone = BudgetTimeZone.zone();
        ZonedDateTime local = now.atZone(zone);
        ZonedDateTime end = switch (period) {
            case DAILY -> local.toLocalDate().plusDays(1).atStartOfDay(zone);
            case WEEKLY -> local.toLocalDate()
                    .with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                    .atStartOfDay(zone);
            case MONTHLY -> local.toLocalDate()
                    .withDayOfMonth(1)
                    .plusMonths(1)
                    .atStartOfDay(zone);
            case LIFETIME -> throw new IllegalStateException("returned above");
        };
        return end.toInstant();
    }
}