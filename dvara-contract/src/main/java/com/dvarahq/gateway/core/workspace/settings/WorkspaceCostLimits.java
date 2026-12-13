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
package com.dvarahq.gateway.core.workspace.settings;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A workspace's cost ceilings and its priority tier, as typed data rather than six keys in a JSONB map.
 *
 * <p><b>Why this is not the open {@code WorkspaceLimits} it was carved out of.</b> That type carried
 * eight fields over one table, and an open build could act on two of them — the two rate limits, which
 * are now {@code WorkspaceRateLimits} there. The six here configure priority admission, the per-call
 * cost gate, the accumulated-spend enforcer, model downgrade and cost anomaly detection, and every one
 * of those engines is commercial. A setting an installation can name and nothing can act on is the
 * defect this split removes.
 *
 * <p>One table still holds both halves, and that is deliberate: they are the same row of the same
 * workspace, and splitting the table would buy a second write path and a second migration for nothing.
 * What follows from it is the rule the repository states — <b>a write here must not disturb the two
 * columns this type cannot see.</b>
 *
 * <p><b>Nullable throughout</b>, the reason unchanged from the type this came from: a workspace that
 * never set a ceiling inherits the install-wide one, and a workspace that set it to zero has asked for
 * something quite different. A sentinel for "unset" is how a limit of zero becomes unenforceable.
 */
public record WorkspaceCostLimits(String workspaceId,
                                  String priorityTier,
                                  Double perCallMaxUsd,
                                  String budgetColdStartPosture,
                                  Integer costDowngradeThresholdPct,
                                  String costDowngradeRules,
                                  Integer costAnomalyThresholdPct) {

    /** A workspace with no stored cost ceiling and no tier. */
    public static WorkspaceCostLimits unset(String workspaceId) {
        return new WorkspaceCostLimits(workspaceId, null, null, null, null, null, null);
    }

    public boolean isUnset() {
        return priorityTier == null && perCallMaxUsd == null && budgetColdStartPosture == null
                && costDowngradeThresholdPct == null && costDowngradeRules == null
                && costAnomalyThresholdPct == null;
    }

    /**
     * Reads the legacy keys out of a metadata map — the migration bridge.
     *
     * <p>Lenient by necessity: it is reading values a store that validated nothing accepted, and a bad
     * one must degrade exactly as it always did. A non-numeric threshold becomes {@code null}
     * ("inherit"), which is what the WARN-and-fall-back code already produced.
     */
    public static WorkspaceCostLimits fromMetadata(String workspaceId, Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return unset(workspaceId);
        }
        return new WorkspaceCostLimits(workspaceId,
                text(metadata.get("priority-tier")),
                positiveDouble(metadata.get("cost.per-call-max-usd")),
                posture(metadata.get("budget.cold-start-posture")),
                percent(metadata.get("cost.downgrade-threshold-pct")),
                text(metadata.get("cost.downgrade-rules")),
                aboveHundred(metadata.get("cost.anomaly-threshold-pct")));
    }

    /** Projects back to the map shape the config bundle carries. Only set fields are emitted. */
    public Map<String, Object> toMetadata() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (priorityTier != null) {
            out.put("priority-tier", priorityTier);
        }
        if (perCallMaxUsd != null) {
            out.put("cost.per-call-max-usd", perCallMaxUsd);
        }
        if (budgetColdStartPosture != null) {
            out.put("budget.cold-start-posture", budgetColdStartPosture);
        }
        if (costDowngradeThresholdPct != null) {
            out.put("cost.downgrade-threshold-pct", costDowngradeThresholdPct);
        }
        if (costDowngradeRules != null) {
            out.put("cost.downgrade-rules", costDowngradeRules);
        }
        if (costAnomalyThresholdPct != null) {
            out.put("cost.anomaly-threshold-pct", costAnomalyThresholdPct);
        }
        return out;
    }

    /**
     * The lowest downgrade threshold that means anything, and the highest.
     *
     * <p>A downgrade threshold is a <b>point inside</b> a budget — the utilisation at which a model
     * is swapped for a cheaper one — so it is meaningless at zero and above the budget.
     */
    public static final int DOWNGRADE_THRESHOLD_MIN_PCT = 1;
    public static final int DOWNGRADE_THRESHOLD_MAX_PCT = 100;

    /**
     * The lowest anomaly threshold that means anything.
     *
     * <p>An anomaly threshold is a <b>multiple of</b> the baseline, not a point inside a budget, so
     * 100 fires the moment spend equals its own baseline — an alarm that is always on rather than a
     * stricter one. The two percentages therefore have opposite ranges, which is the single most
     * confusable thing about this type.
     */
    public static final int ANOMALY_THRESHOLD_MIN_PCT = 101;

    /**
     * Whether a downgrade threshold will actually be honoured.
     *
     * <p><b>Public because the rule has to be stated once.</b> A write surface that enforces its own
     * idea of the range accepts values this parser then discards — the operator is shown the number
     * back on the next render, nothing uses it, and no error is raised anywhere. That happened, in
     * both directions, which is why the bound is a constant with a predicate over it rather than a
     * literal in two modules.
     */
    public static boolean honoursDowngradeThresholdPct(int pct) {
        return pct >= DOWNGRADE_THRESHOLD_MIN_PCT && pct <= DOWNGRADE_THRESHOLD_MAX_PCT;
    }

    /** Whether an anomaly threshold will actually be honoured — see {@link #honoursDowngradeThresholdPct}. */
    public static boolean honoursAnomalyThresholdPct(int pct) {
        return pct >= ANOMALY_THRESHOLD_MIN_PCT;
    }

    private static Integer percent(Object value) {
        Integer parsed = positiveInt(value);
        return parsed != null && honoursDowngradeThresholdPct(parsed) ? parsed : null;
    }

    private static Integer aboveHundred(Object value) {
        Integer parsed = positiveInt(value);
        return parsed != null && honoursAnomalyThresholdPct(parsed) ? parsed : null;
    }

    private static Integer positiveInt(Object value) {
        if (value == null) {
            return null;
        }
        try {
            int parsed = value instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(value).trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double positiveDouble(Object value) {
        if (value == null) {
            return null;
        }
        try {
            double parsed = value instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(value).trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Only a posture the enforcer recognises survives the read.
     *
     * <p>Keeping any non-blank string carried a misspelled {@code closed} into the typed settings table
     * and back out onto the config bundle — propagating a value that means nothing, and reading on a
     * settings page as though it were a setting. Enforcement is unchanged either way: an unrecognised
     * posture and an absent one both resolve to {@code open}. This drops it at the boundary rather than
     * carrying it forward, and the resolver logs it where it is actually read.
     */
    private static String posture(Object value) {
        String raw = text(value);
        if (raw == null) {
            return null;
        }
        return "open".equalsIgnoreCase(raw) || "closed".equalsIgnoreCase(raw)
                ? raw.toLowerCase() : null;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }
}
