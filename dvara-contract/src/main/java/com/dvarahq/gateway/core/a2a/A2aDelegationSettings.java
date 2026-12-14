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

/**
 * One workspace's A2A delegation guard settings, resolved from its own settings over the fleet
 * defaults ({@code a2a.delegation.*}).
 *
 * @param mode                  {@code off}, {@code observe} or {@code enforce}
 * @param cycleRule             what counts as a cycle
 * @param maxDepth              the longest chain allowed, {@value #MIN_DEPTH} to {@value #MAX_DEPTH}
 * @param requireChainForAgents refuse a hop with no chain from an API key bound to an agent
 * @param preset                {@code standard}, or {@code hardened}, under which {@link #cycleRule()} is
 *                              {@code agent} and {@link #requireChainForAgents()} is true whatever they were set to.
 *                              The values as set are kept, so a workspace that opts out of a fleet's hardened preset
 *                              gets the fleet's own values, not the preset's.
 * @param maxHopsPerSession     the most hops one session may forward, counted in the gateways' cluster; 0 is
 *                              no limit. Under {@code hardened}, 0 reads as {@value #HARDENED_MAX_HOPS_PER_SESSION}
 * @param rootKeysStartOnly     under {@code hardened} only: a key marked "may start chains" (a root key) is
 *                              refused on an onward hop, one that arrives with a delegation chain, so a root key is
 *                              used only to start its agent's own work. Ignored under {@code standard}
 * @param requireVerifiedForRoots under {@code hardened} only: a root hop (one with no delegation chain) from
 *                              a root key must carry a grant: a verified {@code DvaraDeleg} chain issued to the key's
 *                              agent, or a verified agent-call field. Service tokens and business-task hops are not
 *                              root keys and are not affected. Ignored under {@code standard}
 */
public record A2aDelegationSettings(A2aDelegationMode mode, A2aDelegationCycleRule cycleRule, int maxDepth,
                                    boolean requireChainForAgents, A2aDelegationPreset preset,
                                    int maxHopsPerSession, boolean rootKeysStartOnly,
                                    boolean requireVerifiedForRoots) {

    public static final int MIN_DEPTH = 1;
    public static final int MAX_DEPTH = 32;

    /** The defaults agreed on 2026-09-28: enforce, agent-skill, depth 8, chain not required. */
    public static final A2aDelegationSettings DEFAULTS =
            new A2aDelegationSettings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL, 8, false);

    /** The workspace keys, read from {@code Workspace.governanceSettings()}. */
    public static final String MODE_KEY = "a2a.delegation.mode";
    public static final String CYCLE_RULE_KEY = "a2a.delegation.cycle-rule";
    public static final String MAX_DEPTH_KEY = "a2a.delegation.max-depth";
    public static final String REQUIRE_CHAIN_KEY = "a2a.delegation.require-chain-for-agents";
    /** {@code standard} or {@code hardened}. */
    public static final String PRESET_KEY = "a2a.delegation.preset";
    /** The session hop budget; 0 is no limit. */
    public static final String MAX_HOPS_PER_SESSION_KEY = "a2a.delegation.max-hops-per-session";
    /** {@code true} or {@code false}: under {@code hardened}, root keys only start chains. */
    public static final String ROOT_KEYS_START_ONLY_KEY = "a2a.delegation.root-keys-start-only";
    /** {@code true} or {@code false}: under {@code hardened}, a root key's root hop must carry a grant. */
    public static final String REQUIRE_VERIFIED_FOR_ROOTS_KEY = "a2a.delegation.require-verified-for-roots";
    /**
     * Every workspace key under {@code a2a.delegation.*}: the guard's, and the verifiable chain's
     * ({@link A2aVerifiedDelegationSettings#KEYS}), which {@link #problems} and {@link #canonical} check and spell too.
     * The forms and the GitOps import read this list; this record carries only the guard's.
     */
    public static final java.util.List<String> KEYS = java.util.List.of(MODE_KEY, CYCLE_RULE_KEY, MAX_DEPTH_KEY,
            REQUIRE_CHAIN_KEY, PRESET_KEY, MAX_HOPS_PER_SESSION_KEY, ROOT_KEYS_START_ONLY_KEY,
            REQUIRE_VERIFIED_FOR_ROOTS_KEY, A2aVerifiedDelegationSettings.MAX_TOKEN_LIFETIME_KEY, A2aVerifiedDelegationSettings.REQUIRE_VERIFIED_KEY,
            A2aVerifiedDelegationSettings.REQUIRE_WORKSPACE_BOUND_KEY);

    /** The largest session hop budget that can be set. */
    public static final int MAX_HOPS_PER_SESSION_LIMIT = 1_000_000;
    /** The session hop budget of the hardened preset when none is set. */
    public static final int HARDENED_MAX_HOPS_PER_SESSION = 200;

    public A2aDelegationSettings {
        if (mode == null) {
            throw new IllegalArgumentException("a2a.delegation.mode is required");
        }
        if (cycleRule == null) {
            throw new IllegalArgumentException("a2a.delegation.cycle-rule is required");
        }
        requireDepth(maxDepth);
        requireMaxHops(maxHopsPerSession);
        if (preset == null) {
            preset = A2aDelegationPreset.STANDARD;
        }
    }

    /** Settings whose root keys need no grant to start a chain. */
    public A2aDelegationSettings(A2aDelegationMode mode, A2aDelegationCycleRule cycleRule, int maxDepth,
                                 boolean requireChainForAgents, A2aDelegationPreset preset, int maxHopsPerSession,
                                 boolean rootKeysStartOnly) {
        this(mode, cycleRule, maxDepth, requireChainForAgents, preset, maxHopsPerSession, rootKeysStartOnly, false);
    }

    /** Settings that do not keep root keys to starting chains. */
    public A2aDelegationSettings(A2aDelegationMode mode, A2aDelegationCycleRule cycleRule, int maxDepth,
                                 boolean requireChainForAgents, A2aDelegationPreset preset, int maxHopsPerSession) {
        this(mode, cycleRule, maxDepth, requireChainForAgents, preset, maxHopsPerSession, false);
    }

    /**
     * Whether a root key (one marked "may start chains") is refused on an onward hop: only under the
     * {@code hardened} preset, and only when the box is ticked.
     */
    @Override
    public boolean rootKeysStartOnly() {
        return hardened() && rootKeysStartOnly;
    }

    /**
     * Whether a root key's root hop must carry a grant (a verified {@code DvaraDeleg} chain or agent-call
     * field): only under the {@code hardened} preset, and only when the box is ticked.
     */
    @Override
    public boolean requireVerifiedForRoots() {
        return hardened() && requireVerifiedForRoots;
    }

    /** Settings with no session hop budget of their own. */
    public A2aDelegationSettings(A2aDelegationMode mode, A2aDelegationCycleRule cycleRule, int maxDepth,
                                 boolean requireChainForAgents, A2aDelegationPreset preset) {
        this(mode, cycleRule, maxDepth, requireChainForAgents, preset, 0);
    }

    /**
     * The session hop budget in force: as set, or, when none is set under the {@code hardened} preset,
     * {@value #HARDENED_MAX_HOPS_PER_SESSION}. 0 is no limit.
     */
    @Override
    public int maxHopsPerSession() {
        return maxHopsPerSession == 0 && hardened() ? HARDENED_MAX_HOPS_PER_SESSION : maxHopsPerSession;
    }

    /** @throws IllegalArgumentException when {@code hops} is outside 0–{@value #MAX_HOPS_PER_SESSION_LIMIT} */
    public static int requireMaxHops(int hops) {
        if (hops < 0 || hops > MAX_HOPS_PER_SESSION_LIMIT) {
            throw new IllegalArgumentException(MAX_HOPS_PER_SESSION_KEY + " must be 0 (no limit) to "
                    + MAX_HOPS_PER_SESSION_LIMIT + ", not " + hops);
        }
        return hops;
    }

    /** What counts as a cycle: {@code agent} under the {@code hardened} preset, else the rule as set. */
    @Override
    public A2aDelegationCycleRule cycleRule() {
        return hardened() ? A2aDelegationCycleRule.AGENT : cycleRule;
    }

    /** Whether agent keys must send their chain: always under the {@code hardened} preset. */
    @Override
    public boolean requireChainForAgents() {
        return hardened() || requireChainForAgents;
    }

    /** Settings under the {@code standard} preset. */
    public A2aDelegationSettings(A2aDelegationMode mode, A2aDelegationCycleRule cycleRule, int maxDepth,
                                 boolean requireChainForAgents) {
        this(mode, cycleRule, maxDepth, requireChainForAgents, A2aDelegationPreset.STANDARD, 0);
    }

    /** True under the {@code hardened} preset. */
    public boolean hardened() {
        return preset == A2aDelegationPreset.HARDENED;
    }

    /** These settings with another mode; the preset and every other value kept. */
    public A2aDelegationSettings withMode(A2aDelegationMode newMode) {
        return new A2aDelegationSettings(newMode, cycleRule, maxDepth, requireChainForAgents, preset,
                maxHopsPerSession, rootKeysStartOnly, requireVerifiedForRoots);   // as set
    }

    /** @throws IllegalArgumentException when {@code depth} is outside {@value #MIN_DEPTH}–{@value #MAX_DEPTH} */
    public static int requireDepth(int depth) {
        if (depth < MIN_DEPTH || depth > MAX_DEPTH) {
            throw new IllegalArgumentException("a2a.delegation.max-depth must be " + MIN_DEPTH + " to " + MAX_DEPTH
                    + ", not " + depth);
        }
        return depth;
    }

    /**
     * A workspace's settings over {@code defaults}: each key the workspace sets replaces the default. Lenient, as every
     * read of stored settings is: a value that does not parse keeps the default for that key, and the default mode is
     * {@code enforce}, so a bad value never turns the guard off. Writes are strict ({@link #problems}).
     *
     * @return the settings, or {@code defaults} itself when the workspace sets none of the keys
     */
    public static A2aDelegationSettings over(java.util.Map<String, ?> workspace, A2aDelegationSettings defaults) {
        if (workspace == null || KEYS.stream().noneMatch(workspace::containsKey)) {
            return defaults;
        }
        // The defaults' values as set, not as their preset makes them.
        A2aDelegationMode mode = defaults.mode();
        A2aDelegationCycleRule rule = defaults.cycleRule;
        int depth = defaults.maxDepth();
        boolean require = defaults.requireChainForAgents;
        A2aDelegationPreset preset = defaults.preset();
        int hops = defaults.maxHopsPerSession;   // As set
        boolean rootKeysStartOnly = defaults.rootKeysStartOnly;   // As set
        boolean requireVerifiedForRoots = defaults.requireVerifiedForRoots;   // As set
        try {
            if (text(workspace.get(MAX_HOPS_PER_SESSION_KEY)) != null) {
                hops = requireMaxHops(Integer.parseInt(text(workspace.get(MAX_HOPS_PER_SESSION_KEY))));
            }
        } catch (IllegalArgumentException ignored) {
            // lenient read: keep the default (NumberFormatException is one)
        }
        try {
            if (text(workspace.get(PRESET_KEY)) != null) preset = A2aDelegationPreset.parse(text(workspace.get(PRESET_KEY)));
        } catch (IllegalArgumentException ignored) {
            // lenient read: keep the default
        }
        try {
            if (text(workspace.get(MODE_KEY)) != null) mode = A2aDelegationMode.parse(text(workspace.get(MODE_KEY)));
        } catch (IllegalArgumentException ignored) {
            // lenient read: keep the default
        }
        try {
            if (text(workspace.get(CYCLE_RULE_KEY)) != null) {
                rule = A2aDelegationCycleRule.parse(text(workspace.get(CYCLE_RULE_KEY)));
            }
        } catch (IllegalArgumentException ignored) {
            // lenient read: keep the default
        }
        try {
            if (text(workspace.get(MAX_DEPTH_KEY)) != null) {
                depth = requireDepth(Integer.parseInt(text(workspace.get(MAX_DEPTH_KEY))));
            }
        } catch (IllegalArgumentException ignored) {
            // lenient read: keep the default (NumberFormatException is one)
        }
        String r = text(workspace.get(REQUIRE_CHAIN_KEY));
        if ("true".equalsIgnoreCase(r)) require = true;
        else if ("false".equalsIgnoreCase(r)) require = false;
        String roots = text(workspace.get(ROOT_KEYS_START_ONLY_KEY));
        if ("true".equalsIgnoreCase(roots)) rootKeysStartOnly = true;
        else if ("false".equalsIgnoreCase(roots)) rootKeysStartOnly = false;
        String grant = text(workspace.get(REQUIRE_VERIFIED_FOR_ROOTS_KEY));
        if ("true".equalsIgnoreCase(grant)) requireVerifiedForRoots = true;
        else if ("false".equalsIgnoreCase(grant)) requireVerifiedForRoots = false;
        return new A2aDelegationSettings(mode, rule, depth, require, preset, hops, rootKeysStartOnly,
                requireVerifiedForRoots);
    }

    /**
     * What is wrong with the {@code a2a.delegation.*} values in {@code settings}, one message per bad key; empty when
     * all are valid or absent. Strict, for every write (Console, Portal, GitOps import): an unknown mode or rule is
     * refused, never read as the default.
     */
    public static java.util.List<String> problems(java.util.Map<String, ?> settings) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (settings == null) {
            return out;
        }
        String mode = text(settings.get(MODE_KEY));
        if (mode != null) {
            try {
                A2aDelegationMode.parse(mode);
            } catch (IllegalArgumentException e) {
                out.add(e.getMessage());
            }
        }
        String rule = text(settings.get(CYCLE_RULE_KEY));
        if (rule != null) {
            try {
                A2aDelegationCycleRule.parse(rule);
            } catch (IllegalArgumentException e) {
                out.add(e.getMessage());
            }
        }
        String depth = text(settings.get(MAX_DEPTH_KEY));
        if (depth != null) {
            try {
                requireDepth(Integer.parseInt(depth));
            } catch (NumberFormatException e) {
                out.add(MAX_DEPTH_KEY + " must be a whole number from " + MIN_DEPTH + " to " + MAX_DEPTH
                        + ", not '" + depth + "'");
            } catch (IllegalArgumentException e) {
                out.add(e.getMessage());
            }
        }
        String require = text(settings.get(REQUIRE_CHAIN_KEY));
        if (require != null && !"true".equalsIgnoreCase(require) && !"false".equalsIgnoreCase(require)) {
            out.add(REQUIRE_CHAIN_KEY + " must be true or false, not '" + require + "'");
        }
        for (String key : java.util.List.of(ROOT_KEYS_START_ONLY_KEY, REQUIRE_VERIFIED_FOR_ROOTS_KEY)) {
            String flag = text(settings.get(key));
            if (flag != null && !"true".equalsIgnoreCase(flag) && !"false".equalsIgnoreCase(flag)) {
                out.add(key + " must be true or false, not '" + flag + "'");
            }
        }
        String hops = text(settings.get(MAX_HOPS_PER_SESSION_KEY));
        if (hops != null) {
            try {
                requireMaxHops(Integer.parseInt(hops));
            } catch (NumberFormatException e) {
                out.add(MAX_HOPS_PER_SESSION_KEY + " must be a whole number from 0 (no limit) to "
                        + MAX_HOPS_PER_SESSION_LIMIT + ", not '" + hops + "'");
            } catch (IllegalArgumentException e) {
                out.add(e.getMessage());
            }
        }
        String preset = text(settings.get(PRESET_KEY));
        if (preset != null) {
            try {
                A2aDelegationPreset.parse(preset);
            } catch (IllegalArgumentException e) {
                out.add(e.getMessage());
            }
        }
        out.addAll(A2aVerifiedDelegationSettings.problems(settings));
        return out;
    }

    /**
     * {@code value} for {@code key} in the form the settings spell it: {@code off}, {@code agent-skill},
     * {@code 8}, {@code true}. The parsers accept any case and {@code _} for {@code -}, but the forms select an option
     * only on the exact value, so every write stores this form and every form reads it. A value that does not parse,
     * or a key that is not one of {@link #KEYS}, is returned unchanged, so strict validation still sees it.
     */
    public static Object canonical(String key, Object value) {
        String s = text(value);
        if (s == null || !(value instanceof CharSequence)) {
            return value;
        }
        try {
            return switch (key) {
                case MODE_KEY -> A2aDelegationMode.parse(s).value();
                case CYCLE_RULE_KEY -> A2aDelegationCycleRule.parse(s).value();
                case MAX_DEPTH_KEY -> String.valueOf(Integer.parseInt(s));
                case REQUIRE_CHAIN_KEY, ROOT_KEYS_START_ONLY_KEY, REQUIRE_VERIFIED_FOR_ROOTS_KEY -> "true".equalsIgnoreCase(s) ? "true"
                        : "false".equalsIgnoreCase(s) ? "false" : value;
                case PRESET_KEY -> A2aDelegationPreset.parse(s).value();
                case MAX_HOPS_PER_SESSION_KEY -> String.valueOf(Integer.parseInt(s));
                default -> A2aVerifiedDelegationSettings.canonical(key, value);
            };
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    /**
     * A copy of {@code map} with each of the keys it holds in its {@linkplain #canonical(String, Object)
     * canonical form}; every other key as it was. {@code null} stays {@code null}.
     */
    public static <V> java.util.Map<String, Object> canonical(java.util.Map<String, V> map) {
        if (map == null) {
            return null;
        }
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>(map);
        for (String key : KEYS) {
            if (out.containsKey(key)) {
                out.put(key, canonical(key, out.get(key)));
            }
        }
        return out;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
