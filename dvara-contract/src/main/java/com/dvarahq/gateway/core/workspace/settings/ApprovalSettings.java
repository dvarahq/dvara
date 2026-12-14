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
 * A workspace's human-approval timeout and timeout action.
 *
 * <p>These two travel with the rules they govern rather than with the unrelated ceilings in
 * {@link WorkspaceCostLimits}: a timeout and a default action are only meaningful next to the list of
 * things that require approval, and splitting them across tables is how one gets changed without the
 * other.
 *
 * <p><b>{@code deny} is the safe value and {@code approve} the deliberate opt-out</b>, so a typo
 * resolving to neither was not harmless: it fell back to the property default, which on an install
 * configured for {@code approve} meant a workspace asking for {@code deny} silently got the
 * opposite. Refused on write now; the lenient read stays.
 *
 * <p>{@code park} is the third action, and the install default: a call nobody decides in time does not run and
 * its approval stays in the queue until someone decides it, or until {@code parkedMaxAgeHours} pass
 * ({@code approval.parked-max-age-hours}; unset uses the install's {@code park-max-age}, 7 days by default).
 */
public record ApprovalSettings(String workspaceId, Integer timeoutSeconds, String defaultAction,
                               Integer parkedMaxAgeHours) {

    /** The timeout action that parks the approval instead of deciding it. */
    public static final String PARK = "park";

    /** The workspace key for how long a parked approval waits before it expires, in hours. */
    public static final String PARKED_MAX_AGE_HOURS_KEY = "approval.parked-max-age-hours";

    /**
     * The workspace key that sends a held MCP tool call's arguments, redacted and capped, with its approval request.
     * Off unless set; read with the YAML 1.1 rule, and a value that cannot be read is off.
     */
    public static final String SHOW_ARGUMENTS_KEY = "approval.show-arguments";

    /** Whether the workspace's settings switch {@link #SHOW_ARGUMENTS_KEY} on. False when absent or unreadable. */
    public static boolean showArguments(Map<String, Object> settings) {
        return settings != null && Boolean.TRUE.equals(
                com.dvarahq.core.workspace.settings.SettingsBooleans.yamlOrFalse(settings.get(SHOW_ARGUMENTS_KEY)));
    }

    /** The settings without a park age. */
    public ApprovalSettings(String workspaceId, Integer timeoutSeconds, String defaultAction) {
        this(workspaceId, timeoutSeconds, defaultAction, null);
    }

    public static ApprovalSettings unset(String workspaceId) {
        return new ApprovalSettings(workspaceId, null, null, null);
    }

    public boolean isUnset() {
        return timeoutSeconds == null && defaultAction == null && parkedMaxAgeHours == null;
    }

    public static ApprovalSettings fromMetadata(String workspaceId, Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return unset(workspaceId);
        }
        return new ApprovalSettings(workspaceId,
                positiveInt(metadata.get("approval.timeout-seconds")),
                knownAction(metadata.get("approval.default-action")),
                positiveInt(metadata.get(PARKED_MAX_AGE_HOURS_KEY)));
    }

    public Map<String, Object> toMetadata() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (timeoutSeconds != null) {
            out.put("approval.timeout-seconds", timeoutSeconds);
        }
        if (defaultAction != null) {
            out.put("approval.default-action", defaultAction);
        }
        if (parkedMaxAgeHours != null) {
            out.put(PARKED_MAX_AGE_HOURS_KEY, parkedMaxAgeHours);
        }
        return out;
    }

    /** Parses a timeout action for a WRITE, refusing what would silently become the install default. */
    public static String parseAction(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toLowerCase();
        if (!isKnownAction(value)) {
            throw new IllegalArgumentException("Unknown approval default action '" + raw
                    + "'. Expected 'park', 'deny' or 'approve' — a value that is none of them does not fall back "
                    + "to 'deny', it falls back to whatever the install is configured for.");
        }
        return value;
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

    private static String knownAction(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim().toLowerCase();
        return isKnownAction(s) ? s : null;
    }

    private static boolean isKnownAction(String value) {
        return value.equals("deny") || value.equals("approve") || value.equals(PARK);
    }
}