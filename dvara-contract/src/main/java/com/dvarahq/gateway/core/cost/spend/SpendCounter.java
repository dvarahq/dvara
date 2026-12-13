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

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * The fleet-visible, approximate spend tally budget enforcement reads on the request path.
 *
 * <p><b>Why this exists at all.</b> Until now {@code AccumulatedSpendEnforcer} derived spend from
 * {@code cost_records} through {@code SpendAggregateRepository} — the durable ledger itself, read
 * synchronously. Once another change moves the ledger write onto the asynchronous shipped path, that read is
 * gone: the pod has no database, and the dollars it just spent are sitting in its own local spool.
 * The counter replaces it with the shape everyone else in this space uses (LiteLLM, Envoy, Portkey):
 * an approximate counter in a fast shared store, incremented in-process, with the durable ledger
 * written separately. Nobody does read-your-writes budget enforcement on the request path.
 *
 * <p><b>Approximate is the contract, not a defect.</b> The counter can lag, and after a total cluster
 * loss it can be short by whatever the fleet spent since the last checkpoint. {@code cost_records}
 * remains the billing truth; this is a control signal. Anywhere the two disagree, the ledger wins and
 * the counter is the thing that gets re-seeded.
 *
 * <p>Units are nano-USD in a {@code long} throughout — {@code BigDecimal} at the edges, integers in
 * the store. A shared counter has to be incremented atomically by many pods at once, and that is a
 * property of integers; nano gives nine decimal places, comfortably finer than a single token of the
 * cheapest model, with headroom to about $9.2 billion in one cell.
 */
public interface SpendCounter {

    /** Nano-USD per USD. */
    BigDecimal NANOS = BigDecimal.valueOf(1_000_000_000L);

    /**
     * Adds a call's cost to the global, workspace and API-key cells for its UTC day.
     *
     * <p>Best-effort by contract: an implementation that cannot reach the shared store logs and
     * returns rather than throwing. A failure to *record* spend must never fail the request that
     * generated it — the ledger write is the one that matters, and it is on a different path.
     */
    void record(String workspaceId, String apiKeyId, Instant at, BigDecimal usd);

    /**
     * Spend over {@code [from, to)} for a cap's scope.
     *
     * <p>A null {@code workspaceId} means the fleet-wide rollup a global cap reads; a null
     * {@code apiKeyId} with a workspace means that workspace across all its keys.
     */
    BigDecimal spend(String workspaceId, String apiKeyId, Instant from, Instant to);

    /**
     * Adds to one cell only, the one {@code spend(workspaceId, cell, …)} reads: a tag cap's cell,
     * {@code BudgetCap.tagCell(key, value)}, under its workspace or, when {@code workspaceId} is null, the
     * global scope. Unlike {@link #record} it touches no workspace or global total, which the call's own
     * {@code record} already counted. A counter that can't keep it leaves tag caps unenforced (fail-open).
     */
    default void recordCell(String workspaceId, String cell, Instant at, BigDecimal usd) {
    }

    /**
     * Adds to a LIFETIME tag cap's cell, {@code SpendBucket.lifetime(workspaceId, cell)}: one cell
     * with no day, which never resets. Default: kept nowhere, so LIFETIME caps read the ledger instead.
     */
    default void recordLifetimeCell(String workspaceId, String cell, BigDecimal usd) {
    }

    /**
     * A LIFETIME tag cap's spend from its cell, or {@code null} when this counter keeps no lifetime cells,
     * in which case the cap reads the ledger.
     */
    default BigDecimal lifetimeSpend(String workspaceId, String cell) {
        return null;
    }

    /**
     * Every live cell as {@code bucket key -> nano-USD}, for the checkpointer.
     *
     * <p>This is the <em>cluster</em> view, not this pod's contribution — which is what makes a
     * checkpoint worth taking. A pod that restarts alone re-reads a counter the surviving pods kept;
     * a checkpoint only matters when the whole cluster went away, and then the last cluster view is
     * the closest thing to the truth that survived outside the database.
     */
    Map<String, Long> snapshot();

    /**
     * Raises each cell to the ledger's value where it is lower, and returns how many it raised.
     *
     * <p>The ledger is the control plane's sum of {@code cost_records}, which lags the counter by the drain interval, so it
     * can only be below a healthy cell. A cell below it lost increments, as a monthly cap enforced against a fifth of
     * the month's spend showed, and raising it restores them. Cells are never lowered. Default: nothing to raise.
     */
    default int raiseTo(Map<String, Long> ledger) {
        return 0;
    }

    /**
     * Fills cells the shared store does not already have, and reports what happened.
     *
     * <p>Absent-only, never overwrite. If the cluster survived the pod's restart its values are
     * authoritative and newer; if the cluster restarted with it, the map is empty and the checkpoint
     * fills it. One rule covers both, and neither can move a live counter backwards.
     */
    SpendSeedOutcome seed(SpendCheckpoint checkpoint);

    /**
     * True when this pod started with no usable seed — the counter is known to be missing history.
     *
     * <p>Read by budget enforcement to apply the D1 cold-start posture: allow by default,
     * refuse for a workspace that has opted into {@code budget.cold-start-posture=closed}.
     */
    boolean degraded();
}