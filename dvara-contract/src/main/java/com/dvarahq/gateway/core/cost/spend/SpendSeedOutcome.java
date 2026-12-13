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

import java.time.Duration;

/**
 * What a pod's cold-start counter seed actually did.
 *
 * <p><b>This is part of decision D1, not instrumentation added afterwards.</b> Fail-open is
 * only defensible if the window is attributable later — an operator asked "how did this workspace
 * exceed a hard cap" must be able to answer it from the trail. So a seed emits an audit event and a
 * metric carrying the source and the checkpoint's age. Without that this would be fail-open with no
 * forensics, which is a materially different decision from the one that was taken.
 *
 * @param source     where the counter's starting values came from
 * @param cellsSeeded how many cells this pod actually wrote (zero when the cluster already had them)
 * @param age        how stale the checkpoint was, or {@link Duration#ZERO} when there wasn't one
 */
public record SpendSeedOutcome(Source source, int cellsSeeded, Duration age) {

    public enum Source {
        /** The shared store already held counters — another pod survived. Nothing was seeded. */
        CLUSTER,
        /** Seeded from this pod's local checkpoint. Under-counts by whatever the fleet spent since. */
        CHECKPOINT,
        /**
         * No cluster values and no usable checkpoint. Counters start at zero and every cap looks
         * unspent until the period's traffic re-accumulates. The alertable case.
         */
        ZERO
    }

    public static SpendSeedOutcome cluster() {
        return new SpendSeedOutcome(Source.CLUSTER, 0, Duration.ZERO);
    }

    public static SpendSeedOutcome zero() {
        return new SpendSeedOutcome(Source.ZERO, 0, Duration.ZERO);
    }

    public static SpendSeedOutcome fromCheckpoint(int cellsSeeded, Duration age) {
        return new SpendSeedOutcome(Source.CHECKPOINT, cellsSeeded, age);
    }

    /**
     * True when this pod could not establish the counter's history at all — see
     * {@link SpendCounter#degraded()}.
     *
     * <p><b>A checkpoint seed is not degraded, and that distinction is the whole of D1.</b> Option C
     * <em>is</em> seeding from a checkpoint; its residual — whatever the fleet spent in the last ten
     * seconds — is the exposure the decision accepted. Treating it as degraded would refuse a
     * {@code closed}-posture workspace on every ordinary pod restart, with no event that ever clears it,
     * which turns an opt-in strictness into an outage. {@link Source#ZERO} is the case the decision
     * left open: no cluster and no checkpoint, which is a start with both the cluster and the control
     * plane unavailable — and it clears as soon as either comes back.
     */
    public boolean degraded() {
        return source == Source.ZERO;
    }
}