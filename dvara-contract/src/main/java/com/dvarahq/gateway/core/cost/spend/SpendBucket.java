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
package com.dvarahq.gateway.core.cost.spend;

import java.time.Instant;
import java.time.LocalDate;

/**
 * One counter cell: a (scope, day) pair, the day being the local date in the budget time zone.
 *
 * <p><b>Three rollup levels, written on every call, deliberately.</b> Budget caps come in exactly
 * three shapes — global, per-workspace, per-API-key — and the counter is read on the request path. If
 * only the finest cell were written, answering "what has this workspace spent" would mean scanning the
 * cluster map for every key that workspace owns, on every request. Writing the rollups at record time
 * makes every read {@code O(days in period)} instead, which is the only shape that survives the hot
 * path. The cost is three cluster writes per call rather than one.
 *
 * <p><b>Days, not periods.</b> A cell is a calendar day in the budget time zone
 * ({@link com.dvarahq.gateway.core.cost.BudgetTimeZone}, UTC unless set), so a period, which starts at
 * midnight in that zone, is a whole number of cells. A period read sums the days it
 * spans. Bucketing by period instead would mean a monthly cap and a daily cap on the same workspace
 * keeping two independent tallies of the same dollars, and a period boundary would need a migration
 * of live counters. Days compose into any period; periods do not compose into each other.
 */
public record SpendBucket(String workspaceId, String apiKeyId, LocalDate day) {

    /** Stands in for "every workspace" in the fleet-wide rollup a global cap reads. */
    public static final String GLOBAL = "_global";

    /** Stands in for "every key of this workspace" in the workspace-level rollup. */
    public static final String ALL_KEYS = "_all";

    /**
     * Field separator. A vertical tab rather than a colon or a slash: workspace ids and API key ids are
     * caller-supplied strings, and a separator that can appear inside one would let a crafted id land
     * a workspace's spend in another workspace's cell. Nothing that reaches here contains a control
     * character, and {@link #parse(String)} rejects a key that does not split into exactly three.
     */
    private static final String SEP = "\u000b";

    public static SpendBucket forKey(String workspaceId, String apiKeyId, Instant at) {
        return new SpendBucket(norm(workspaceId), norm(apiKeyId), day(at));
    }

    public static SpendBucket forWorkspace(String workspaceId, Instant at) {
        return new SpendBucket(norm(workspaceId), ALL_KEYS, day(at));
    }

    public static SpendBucket global(Instant at) {
        return new SpendBucket(GLOBAL, ALL_KEYS, day(at));
    }

    /**
     * The day a lifetime cell carries: a lifetime cap's spend is one cell with no day, which a
     * period read never reaches, since no period starts in 1970.
     */
    public static final LocalDate LIFETIME = LocalDate.EPOCH;

    /** A LIFETIME tag cap's one cell for {@code cell} under its workspace, or the global scope. */
    public static SpendBucket lifetime(String workspaceId, String cell) {
        return new SpendBucket(workspaceId == null ? GLOBAL : workspaceId, cell, LIFETIME);
    }

    public boolean isLifetime() {
        return LIFETIME.equals(day);
    }

    public static LocalDate day(Instant at) {
        return LocalDate.ofInstant(at, com.dvarahq.gateway.core.cost.BudgetTimeZone.zone());
    }

    /** The counter-map key, and the checkpoint's on-disk key. */
    public String key() {
        return workspaceId + SEP + apiKeyId + SEP + day;
    }

    /** Inverse of {@link #key()}. Returns {@code null} for anything that is not a well-formed key. */
    public static SpendBucket parse(String key) {
        if (key == null) {
            return null;
        }
        String[] parts = key.split(SEP, -1);
        if (parts.length != 3) {
            return null;
        }
        try {
            return new SpendBucket(parts[0], parts[1], LocalDate.parse(parts[2]));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String norm(String v) {
        return v == null || v.isBlank() ? "unknown" : v;
    }
}