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
package com.dvarahq.a2a.core.delegation;

import com.dvarahq.gateway.core.a2a.A2aDelegationCycleRule;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aDelegationPreset;
import com.dvarahq.gateway.core.a2a.A2aDelegationSettings;
import com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Fleet defaults of the A2A delegation guard, prefix {@code a2a.delegation}. A workspace's own settings
 * override them. The signing key is separate: {@code dvara.a2a.delegation.signing-secret}.
 */
@ConfigurationProperties(prefix = "a2a.delegation")
public class A2aDelegationProperties {

    /** {@code off}, {@code observe} or {@code enforce} (the default, agreed 2026-09-28). */
    private A2aDelegationMode mode = A2aDelegationMode.ENFORCE;

    /**
     * How long a chain lives, from its root hop. It is never extended, so a stolen token is short-lived. A hop that
     * returns an expired chain is refused with {@code A2A_DELEGATION_CHAIN_INVALID}.
     */
    private Duration chainTtl = Duration.ofMinutes(15);

    /**
     * BR-002 — how long a chain that records its run's caller lives, from its root hop: long enough for a run
     * to outlive its caller's token (a wait for an approval) and still be narrowed to that caller. Never extended.
     * The longer of this and {@code chain-ttl} applies to such a chain; a chain with no caller keeps {@code chain-ttl}.
     */
    private Duration callerChainTtl = Duration.ofHours(1);

    /** {@code agent} or {@code agent-skill} (the default): what counts as a cycle. */
    private A2aDelegationCycleRule cycleRule = A2aDelegationCycleRule.AGENT_SKILL;

    /** The longest chain allowed, 1 to 32; default 8. */
    private int maxDepth = 8;

    /** Refuse a hop with no chain from an API key bound to an agent; default false. */
    private boolean requireChainForAgents = false;

    /**
     * The fleet's preset: {@code standard} (the default) or {@code hardened}, which requires chains from
     * agents and uses the {@code agent} cycle rule. A workspace's own preset wins.
     */
    private A2aDelegationPreset preset = A2aDelegationPreset.STANDARD;

    /**
     * The fleet's session hop budget: the most hops one session may forward, counted in the gateways'
     * cluster. 0 (the default) is no limit; under the hardened preset, 0 means
     * {@value A2aDelegationSettings#HARDENED_MAX_HOPS_PER_SESSION}. A workspace's own wins.
     */
    private int maxHopsPerSession = 0;

    /**
     * How long a hop waits for the cluster's session hop count. When it cannot be read in time the hop is
     * refused under the hardened preset and let through elsewhere.
     */
    private Duration hopBudgetTimeout = Duration.ofMillis(100);

    /**
     * The fewest gateways the cluster must have for the session hop count to be used. Below it, a
     * gateway that sees fewer members refuses to read the count, the hardened preset refuses the hop with
     * {@code 503 A2A_DELEGATION_HOP_BUDGET_BELOW_QUORUM}, and other presets let it through uncounted. Set it to a
     * majority of the gateways (2 of 3), so only one side of a split keeps counting. 0 (the default) and 1 are off.
     * Above 1 on a gateway with no cluster, the gateway does not start. Fleet-wide only.
     */
    private int hopBudgetMinClusterSize = 0;

    /**
     * The fleet default of {@code a2a.delegation.root-keys-start-only}: under the hardened preset, a key
     * marked "may start chains" is refused on a hop that arrives with a delegation chain. Default false.
     */
    private boolean rootKeysStartOnly = false;

    /**
     * The fleet default of {@code a2a.delegation.require-verified-for-roots}: under the hardened preset, a root
     * hop from a key marked "may start chains" must carry a grant, a verified {@code DvaraDeleg} chain issued to the
     * key's agent or a verified agent-call field, or it is refused with {@code A2A_DELEGATION_ROOT_GRANT_REQUIRED}.
     * Default false.
     */
    private boolean requireVerifiedForRoots = false;

    /**
     * The most blocks a verifiable chain ({@code X-Dvara-Delegated-Authorization: DvaraDeleg …}) may
     * have, 1 to 32; default 8 (design § 3, § 9). Not the guard's {@link #maxDepth}: that bounds the gateway's own
     * chain. Fleet-wide only.
     */
    private int maxChainDepth = 8;

    /** The largest {@code DvaraDeleg} header value read, in bytes; default 16384 (design § 3, § 9). */
    private int maxHeaderBytes = 16 * 1024;

    /**
     * The longest {@code exp - nbf} accepted on any block of a verifiable chain, in seconds; default 900
     * (15 minutes, the design's example and the guard's own chain TTL). A longer block is refused {@code expired}
     * (design § 6, § 16.4). A workspace's own {@code a2a.delegation.max-token-lifetime-seconds} can lower
     * it for that workspace, never raise it. 1 to 86400, the workspace's own range. Unbounded, an operator could
     * set a ceiling of years, and a long-lived chain could then be accepted, which design § 16.4 rules out.
     */
    private long maxTokenLifetimeSeconds = 900;

    public int getMaxChainDepth() {
        return maxChainDepth;
    }

    public void setMaxChainDepth(int maxChainDepth) {
        if (maxChainDepth < 1 || maxChainDepth > 32) {
            throw new IllegalArgumentException("a2a.delegation.max-chain-depth must be 1 to 32");
        }
        this.maxChainDepth = maxChainDepth;
    }

    public int getMaxHeaderBytes() {
        return maxHeaderBytes;
    }

    public void setMaxHeaderBytes(int maxHeaderBytes) {
        if (maxHeaderBytes < 1) {
            throw new IllegalArgumentException("a2a.delegation.max-header-bytes must be positive");
        }
        this.maxHeaderBytes = maxHeaderBytes;
    }

    public long getMaxTokenLifetimeSeconds() {
        return maxTokenLifetimeSeconds;
    }

    public void setMaxTokenLifetimeSeconds(long maxTokenLifetimeSeconds) {
        if (maxTokenLifetimeSeconds < 1
                || maxTokenLifetimeSeconds > A2aVerifiedDelegationSettings.MAX_TOKEN_LIFETIME_LIMIT) {
            throw new IllegalArgumentException("a2a.delegation.max-token-lifetime-seconds must be 1 to "
                    + A2aVerifiedDelegationSettings.MAX_TOKEN_LIFETIME_LIMIT);
        }
        this.maxTokenLifetimeSeconds = maxTokenLifetimeSeconds;
    }

    public int getMaxHopsPerSession() {
        return maxHopsPerSession;
    }

    public void setMaxHopsPerSession(int maxHopsPerSession) {
        this.maxHopsPerSession = A2aDelegationSettings.requireMaxHops(maxHopsPerSession);
    }

    public boolean isRootKeysStartOnly() {
        return rootKeysStartOnly;
    }

    public void setRootKeysStartOnly(boolean rootKeysStartOnly) {
        this.rootKeysStartOnly = rootKeysStartOnly;
    }

    public boolean isRequireVerifiedForRoots() {
        return requireVerifiedForRoots;
    }

    public void setRequireVerifiedForRoots(boolean requireVerifiedForRoots) {
        this.requireVerifiedForRoots = requireVerifiedForRoots;
    }

    public int getHopBudgetMinClusterSize() {
        return hopBudgetMinClusterSize;
    }

    public void setHopBudgetMinClusterSize(int hopBudgetMinClusterSize) {
        if (hopBudgetMinClusterSize < 0) {
            throw new IllegalArgumentException("a2a.delegation.hop-budget-min-cluster-size must be 0 (off) or more, not "
                    + hopBudgetMinClusterSize);
        }
        this.hopBudgetMinClusterSize = hopBudgetMinClusterSize;
    }

    public Duration getHopBudgetTimeout() {
        return hopBudgetTimeout;
    }

    public void setHopBudgetTimeout(Duration hopBudgetTimeout) {
        this.hopBudgetTimeout = hopBudgetTimeout;
    }

    public A2aDelegationPreset getPreset() {
        return preset;
    }

    public void setPreset(A2aDelegationPreset preset) {
        this.preset = preset;
    }

    public A2aDelegationCycleRule getCycleRule() {
        return cycleRule;
    }

    public void setCycleRule(A2aDelegationCycleRule cycleRule) {
        this.cycleRule = cycleRule;
    }

    public int getMaxDepth() {
        return maxDepth;
    }

    public void setMaxDepth(int maxDepth) {
        this.maxDepth = A2aDelegationSettings.requireDepth(maxDepth);
    }

    public boolean isRequireChainForAgents() {
        return requireChainForAgents;
    }

    public void setRequireChainForAgents(boolean requireChainForAgents) {
        this.requireChainForAgents = requireChainForAgents;
    }

    /** The fleet defaults as settings. */
    public A2aDelegationSettings defaults() {
        return new A2aDelegationSettings(mode != null ? mode : A2aDelegationMode.ENFORCE,
                cycleRule != null ? cycleRule : A2aDelegationCycleRule.AGENT_SKILL, maxDepth, requireChainForAgents,
                preset != null ? preset : A2aDelegationPreset.STANDARD, maxHopsPerSession, rootKeysStartOnly,
                requireVerifiedForRoots);
    }

    public A2aDelegationMode getMode() {
        return mode;
    }

    public void setMode(A2aDelegationMode mode) {
        this.mode = mode;
    }

    public Duration getCallerChainTtl() {
        return callerChainTtl;
    }

    public void setCallerChainTtl(Duration callerChainTtl) {
        this.callerChainTtl = callerChainTtl;
    }

    public Duration getChainTtl() {
        return chainTtl;
    }

    public void setChainTtl(Duration chainTtl) {
        this.chainTtl = chainTtl;
    }
}
