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

/**
 * What a workspace wants to happen when the spend counter has no history to enforce against (D1
 * another change).
 *
 * <p><b>Open is the default, and it is a deliberate choice about whose interest is served.</b> A hard
 * cap is a control a workspace sets to protect <em>itself</em> from a runaway agent. Briefly exceeding
 * it during a cluster-wide restart harms that workspace less than being refused, and refusing would
 * mean rejecting production traffic for paying, capped workspaces during an incident they did not
 * cause. It is also the house posture: the per-call cost gate, the provider rate-limit tracker and
 * the ML classifier all fail open.
 *
 * <p><b>Closed exists because "never exceed" is sometimes contractual.</b> Set
 * {@code Workspace.metadata["budget.cold-start-posture"] = "closed"} and that one workspace is refused
 * while the counter is degraded, without imposing the availability cost on everyone else — the same
 * shape as the per-call cost override {@code cost.per-call-max-usd}.
 */
public enum ColdStartPosture {

    /** Allow, and let the counter re-accumulate. Bounded overspend, no availability loss. */
    OPEN,

    /** Refuse capped requests while the counter is degraded. Never-exceed, at the cost of the outage. */
    CLOSED;

    /** The workspace-metadata key that selects a non-default posture. */
    public static final String METADATA_KEY = "budget.cold-start-posture";

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ColdStartPosture.class);

    /** One WARN per distinct bad value per JVM — this is on the degraded path, which can last. */
    private static final java.util.Set<String> WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Resolves a metadata value. Anything unrecognised — including null — is {@link #OPEN}: a
     * typo in a metadata map must not silently switch a workspace into refusing traffic.
     *
     * <p><b>But it says so now.</b> The fail-open is deliberate and unchanged; what was wrong is that
     * it was invisible. A workspace that wrote {@code clsoed} believes it opted into never-exceed and
     * is being served on {@code open} — the opposite of what it asked for, at the one moment the
     * setting matters — and nothing anywhere reported it. An unrecognised value now logs once per
     * distinct spelling, naming the value and what is being done instead.</p>
     */
    public static ColdStartPosture from(Object value) {
        if (value == null) {
            return OPEN;
        }
        String raw = value.toString().trim();
        if ("closed".equalsIgnoreCase(raw)) {
            return CLOSED;
        }
        if (!raw.isEmpty() && !"open".equalsIgnoreCase(raw) && WARNED.add(raw.toLowerCase())) {
            log.warn("Unrecognised {}='{}' — treating this workspace as '{}'. A workspace that meant "
                            + "'closed' is being allowed to overspend on a degraded counter; a typo is "
                            + "not read as 'closed' on purpose, because that would refuse its traffic.",
                    METADATA_KEY, raw, OPEN.name().toLowerCase());
        }
        return OPEN;
    }
}