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


import java.time.Instant;
import java.time.LocalDate;

/**
 * Bounded spend reader for budget enforcement. Replaces the per-request unbounded
 * {@code SUM(total_cost)} scan of {@code cost_records} with a read split into two parts:
 *
 * <ul>
 *   <li><b>Settled whole days</b> — a closed UTC day's spend is immutable, so it is derived from the
 *       ledger <em>once</em> (materialize-on-miss) and cached in {@code workspace_spend_daily} as an
 *       immutable partial. Correct by construction — it cannot drift, so there is nothing to
 *       reconcile.</li>
 *   <li><b>Hot tail</b> — today (plus a short settle margin) is still moving, so it is always read
 *       live from {@code cost_records}. Bounded to ~1 day of rows regardless of workspace age.</li>
 * </ul>
 *
 * <p>The design rationale, worked example, and failure modes are in
 * {@code docs/17_spend_preaggregation_design.md}.</p>
 *
 * <p>Backed by a database; there is no in-memory fallback (like the other metering
 * repositories, it requires a datasource). Per-workspace / per-key reads filter by {@code workspaceId};
 * a fleet-wide roll-up for global budgets is {@link #spendForPeriodGlobal}.</p>
 */
public interface SpendAggregateRepository {

    /**
     * Returns the spend for one budget scope over the half-open window {@code [from, to)}.
     * {@code apiKey == null} reads the workspace-total rollup; a non-null key reads that key's spend.
     * Whole settled days come from cached immutable partials (derived from the ledger on first read);
     * the hot tail (today ± the settle margin) is read live from {@code cost_records}. The read is
     * fail-safe: if the partials cache is unavailable it degrades to a full live ledger scan
     * (correct, unoptimized) rather than returning a wrong number.
     *
     * <p>The settle margin is a property of the reader (configured once), not a per-call parameter, so
     * every caller — data-plane enforcement and the admin usage endpoint alike — sees the same
     * settled/hot boundary without threading config through. Both {@code costUsd} and
     * {@code requestCount} are returned; callers use whichever they need.</p>
     *
     * @param workspaceId the scope owner (required; {@code null} → {@link SpendSlice#ZERO} — for a
     *                 fleet-wide global budget use {@link #spendForPeriodGlobal})
     * @param apiKey   the API key id, or {@code null} for the workspace-total rollup
     * @param from     inclusive window start (a budget period start — UTC-midnight-aligned)
     * @param to       exclusive window end (a budget period end)
     */
    SpendSlice spendForPeriod(String workspaceId, String apiKey, Instant from, Instant to);

    /**
     * Fleet-wide spend across <b>all workspaces</b> over {@code [from, to)} — the roll-up a global budget
     * ({@code workspace_id = NULL, api_key_id = NULL}) enforces on. Same settled-partials + hot-tail
     * split as {@link #spendForPeriod}, but the ledger scans drop the {@code workspace_id} predicate and
     * the settled partials are cached under a reserved fleet sentinel scope — so the read stays bounded
     * and never double-counts a workspace's own partials. Without this a global budget's spend computes as
     * {@code $0} (a {@code workspace_id = NULL} predicate matches no rows) and never enforces.
     *
     * @param from inclusive window start (a budget period start — UTC-midnight-aligned)
     * @param to   exclusive window end (a budget period end)
     */
    SpendSlice spendForPeriodGlobal(Instant from, Instant to);

    /**
     * What calls carrying {@code tagKey = tagValue} cost in the window, in one workspace, or in all
     * of them when {@code workspaceId} is null. The ledger read behind a tag cap on a pod with no spend
     * counter.
     */
    default SpendSlice spendForTag(String workspaceId, String tagKey, String tagValue, Instant from, Instant to) {
        return SpendSlice.ZERO;
    }

    /**
     * Retention sweep: deletes immutable partials older than {@code cutoff} (exclusive). Returns rows
     * removed. Deliberately <b>fleet-wide</b> (no {@code workspace_id} filter) — it is a cross-workspace
     * maintenance sweep of a purely-derived cache, not a workspace-scoped read/write of authoritative
     * data. A deleted partial that a live period still needs simply re-materializes on the next read;
     * the retention floor is clamped above the longest budget period so this stays cheap, not wrong.
     */
    int deleteOlderThan(LocalDate cutoff);
}