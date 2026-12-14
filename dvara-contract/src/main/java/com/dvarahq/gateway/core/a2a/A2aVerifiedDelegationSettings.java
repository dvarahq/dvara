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
package com.dvarahq.gateway.core.a2a;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One workspace's enforcement settings for the verifiable delegation chain ({@code X-Dvara-Delegated-
 * Authorization: DvaraDeleg …}, design {@code docs/18_a2a_delegation_crypto_design.md} § 9). Read from
 * {@code Workspace.governanceSettings()}, beside the delegation guard's keys ({@link A2aDelegationSettings}).
 *
 * <p>All three only tighten. With none set, a workspace runs as it did before these settings: the fleet's lifetime ceiling,
 * a bearer token in the header is forwarded unverified, and a {@code ver: 1} chain is accepted.
 *
 * @param maxTokenLifetimeSeconds the longest {@code exp - nbf} this workspace accepts on any block, in seconds; 0 when
 *                                the workspace sets none. It can only lower the fleet's
 *                                {@code a2a.delegation.max-token-lifetime-seconds} ({@link #lifetimeCeiling})
 * @param requireVerified         refuse a hop whose {@code X-Dvara-Delegated-Authorization} is a bearer token, not a
 *                                {@code DvaraDeleg} chain. A hop with no header is not affected
 * @param requireWorkspaceBound   refuse a chain that does not name its workspace: a {@code ver: 1} chain
 *                                (ADR {@code A2A-DELEGATION-TOKEN-FORMAT.md} § 14, § 17). A hop with no chain, or with a
 *                                bearer token, is not affected
 */
public record A2aVerifiedDelegationSettings(long maxTokenLifetimeSeconds, boolean requireVerified,
                                            boolean requireWorkspaceBound) {

    public static final String MAX_TOKEN_LIFETIME_KEY = "a2a.delegation.max-token-lifetime-seconds";
    public static final String REQUIRE_VERIFIED_KEY = "a2a.delegation.require-verified";
    /** {@code true} or {@code false}: accept only {@code ver: 2} chains, which name the workspace. */
    public static final String REQUIRE_WORKSPACE_BOUND_KEY = "a2a.delegation.require-workspace-bound";
    public static final List<String> KEYS = List.of(MAX_TOKEN_LIFETIME_KEY, REQUIRE_VERIFIED_KEY,
            REQUIRE_WORKSPACE_BOUND_KEY);

    /** The largest lifetime a workspace can set: one day. A longer one could never apply under the fleet's ceiling. */
    public static final long MAX_TOKEN_LIFETIME_LIMIT = 86_400;

    /** A workspace that sets none of the keys. */
    public static final A2aVerifiedDelegationSettings NONE = new A2aVerifiedDelegationSettings(0, false, false);

    public A2aVerifiedDelegationSettings {
        if (maxTokenLifetimeSeconds < 0 || maxTokenLifetimeSeconds > MAX_TOKEN_LIFETIME_LIMIT) {
            throw new IllegalArgumentException(MAX_TOKEN_LIFETIME_KEY + " must be 1 to " + MAX_TOKEN_LIFETIME_LIMIT
                    + ", not " + maxTokenLifetimeSeconds);
        }
    }

    /** Settings that accept a {@code ver: 1} chain. */
    public A2aVerifiedDelegationSettings(long maxTokenLifetimeSeconds, boolean requireVerified) {
        this(maxTokenLifetimeSeconds, requireVerified, false);
    }

    /**
     * The lifetime ceiling in force: the workspace's when it is lower than {@code fleetSeconds}, else the fleet's. A
     * workspace can shorten the lifetime a chain may have, never lengthen it.
     */
    public long lifetimeCeiling(long fleetSeconds) {
        return maxTokenLifetimeSeconds > 0 ? Math.min(maxTokenLifetimeSeconds, fleetSeconds) : fleetSeconds;
    }

    /**
     * The workspace's settings from its governance settings. Lenient, as every read of stored settings is: a value that
     * does not parse is treated as not set. Writes are strict ({@link #problems}).
     */
    public static A2aVerifiedDelegationSettings over(Map<String, ?> workspace) {
        if (workspace == null || KEYS.stream().noneMatch(workspace::containsKey)) {
            return NONE;
        }
        long lifetime = 0;
        try {
            String s = text(workspace.get(MAX_TOKEN_LIFETIME_KEY));
            if (s != null) {
                lifetime = requireLifetime(Long.parseLong(s));
            }
        } catch (IllegalArgumentException ignored) {
            // lenient read: not set (NumberFormatException is one)
        }
        boolean require = "true".equalsIgnoreCase(text(workspace.get(REQUIRE_VERIFIED_KEY)));
        boolean bound = "true".equalsIgnoreCase(text(workspace.get(REQUIRE_WORKSPACE_BOUND_KEY)));
        return new A2aVerifiedDelegationSettings(lifetime, require, bound);
    }

    /** What is wrong with these keys in {@code settings}, one message per bad key; empty when valid or absent. */
    public static List<String> problems(Map<String, ?> settings) {
        List<String> out = new ArrayList<>();
        if (settings == null) {
            return out;
        }
        String lifetime = text(settings.get(MAX_TOKEN_LIFETIME_KEY));
        if (lifetime != null) {
            try {
                requireLifetime(Long.parseLong(lifetime));
            } catch (NumberFormatException e) {
                out.add(MAX_TOKEN_LIFETIME_KEY + " must be a whole number of seconds from 1 to "
                        + MAX_TOKEN_LIFETIME_LIMIT + ", not '" + lifetime + "'");
            } catch (IllegalArgumentException e) {
                out.add(e.getMessage());
            }
        }
        for (String key : List.of(REQUIRE_VERIFIED_KEY, REQUIRE_WORKSPACE_BOUND_KEY)) {
            String flag = text(settings.get(key));
            if (flag != null && !"true".equalsIgnoreCase(flag) && !"false".equalsIgnoreCase(flag)) {
                out.add(key + " must be true or false, not '" + flag + "'");
            }
        }
        return out;
    }

    /**
     * {@code value} for {@code key} in the form the settings spell it ({@code 300}, {@code true}); a value that does
     * not parse, or another key, is returned unchanged so strict validation still sees it.
     */
    public static Object canonical(String key, Object value) {
        String s = text(value);
        if (s == null || !(value instanceof CharSequence)) {
            return value;
        }
        try {
            return switch (key) {
                case MAX_TOKEN_LIFETIME_KEY -> String.valueOf(Long.parseLong(s));
                case REQUIRE_VERIFIED_KEY, REQUIRE_WORKSPACE_BOUND_KEY -> "true".equalsIgnoreCase(s) ? "true"
                        : "false".equalsIgnoreCase(s) ? "false" : value;
                default -> value;
            };
        } catch (NumberFormatException e) {
            return value;
        }
    }

    /** @throws IllegalArgumentException when {@code seconds} is outside 1–{@value #MAX_TOKEN_LIFETIME_LIMIT} */
    public static long requireLifetime(long seconds) {
        if (seconds < 1 || seconds > MAX_TOKEN_LIFETIME_LIMIT) {
            throw new IllegalArgumentException(MAX_TOKEN_LIFETIME_KEY + " must be 1 to " + MAX_TOKEN_LIFETIME_LIMIT
                    + " seconds, not " + seconds);
        }
        return seconds;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
