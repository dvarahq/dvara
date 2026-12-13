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

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * The time zone budget periods follow: a DAILY cap resets at midnight here, WEEKLY on Monday,
 * MONTHLY on the 1st. One zone per installation, set with {@code dvara.budget.time-zone}; UTC unless set.
 *
 * <p>A setting, not the operating system's zone: containers run in UTC wherever they are, and every
 * gateway pod must agree, because the spend counter's day cells are keyed by the local date in this zone.
 * Static, because the period calculator and the counter's bucket are static utilities read on the request
 * path; it is set once at startup.
 */
public final class BudgetTimeZone {

    private static volatile ZoneId zone = ZoneOffset.UTC;

    private BudgetTimeZone() {
    }

    public static ZoneId zone() {
        return zone;
    }

    /**
     * Sets the zone from its IANA id ({@code America/Los_Angeles}); blank means UTC. An unknown id is
     * refused, so a typo fails startup instead of quietly resetting caps at UTC midnight.
     */
    public static ZoneId configure(String id) {
        if (id == null || id.isBlank()) {
            zone = ZoneOffset.UTC;
            return zone;
        }
        ZoneId parsed;
        try {
            parsed = ZoneId.of(id.trim());
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("dvara.budget.time-zone '" + id
                    + "' is not a time zone. Use an IANA id such as America/Los_Angeles, or leave it unset for UTC.", e);
        }
        if (parsed instanceof ZoneOffset || parsed.getId().startsWith("UTC") || parsed.getId().startsWith("GMT")) {
            // A fixed offset keeps no daylight saving, and PostgreSQL reads a POSIX-style offset with the
            // sign reversed, so a region id is required. Plain UTC is the one fixed zone allowed.
            if (!parsed.normalized().equals(ZoneOffset.UTC)) {
                throw new IllegalArgumentException("dvara.budget.time-zone '" + id
                        + "' is a fixed offset. Use a region id such as Asia/Kolkata or America/Chicago.");
            }
            parsed = ZoneOffset.UTC;
        }
        zone = parsed;
        return zone;
    }

    /** The zone's name as PostgreSQL's {@code AT TIME ZONE} takes it: the IANA id, or {@code UTC}. */
    public static String sqlName() {
        ZoneId z = zone;
        return z instanceof ZoneOffset ? "UTC" : z.getId();
    }
}
