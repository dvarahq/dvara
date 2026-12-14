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

import com.dvarahq.core.status.GatewayStatusSection;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Whether this pod can run the delegation guard at all. With no usable signing key every workspace runs as
 * {@code mode: off}, whatever its setting. That was one startup log line; it is now also
 *
 * <ul>
 *   <li>a block on {@code /actuator/gateway-status}, {@code a2aDelegation}, with a warning the control plane dashboard
 *       shows, and</li>
 *   <li>the gauge {@code dvara_a2a_delegation_guard_active{reason}}: 1 when the guard can run, 0 when it cannot.</li>
 * </ul>
 *
 * <p>{@code reason} is {@code configured} or {@code audit_derived} when the guard can run, and {@code no_secret} or
 * {@code unsafe_secret} when it cannot. Never the secret.
 *
 * <p>The block also says which mode the fleet asks for ({@code configuredMode}, {@code a2a.delegation.mode})
 * and which one this pod runs ({@code effectiveMode}: {@code off} when it cannot sign), so "enforce" in the
 * configuration is never read as protection the pod does not give. A workspace's own mode applies over the fleet's
 * only while the pod can sign.
 */
public final class A2aDelegationGuardStatus implements GatewayStatusSection {

    static final String WARNING_NO_SECRET = "A2A delegation guard is OFF on this pod: neither "
            + "dvara.a2a.delegation.signing-secret nor dvara.audit.hmac-secret is set, so no delegation chain is "
            + "checked or forwarded, whatever each workspace's a2a.delegation.mode says";
    static final String WARNING_UNSAFE_SECRET = "A2A delegation guard is OFF on this pod: its signing secret is a "
            + "published placeholder or shorter than 32 bytes, so no delegation chain is checked or forwarded";

    private final A2aDelegationSigner signer;
    private final A2aDelegationProperties properties;

    public A2aDelegationGuardStatus(A2aDelegationSigner signer, MeterRegistry meterRegistry) {
        this(signer, new A2aDelegationProperties(), meterRegistry);
    }

    public A2aDelegationGuardStatus(A2aDelegationSigner signer, A2aDelegationProperties properties,
                                    MeterRegistry meterRegistry) {
        this.signer = signer;
        this.properties = properties != null ? properties : new A2aDelegationProperties();
        if (meterRegistry != null) {
            Gauge.builder("dvara_a2a_delegation_guard_active", this, s -> s.active() ? 1 : 0)
                    .description("1 when this pod can run the A2A delegation guard; 0 when it runs as off for "
                            + "want of a usable signing key")
                    .tag("reason", reason())
                    .register(meterRegistry);
        }
    }

    /** True when chains can be signed, so each workspace's mode applies. */
    public boolean active() {
        return signer.available();
    }

    /** {@code configured}, {@code audit_derived}, {@code no_secret} or {@code unsafe_secret}. */
    public String reason() {
        return switch (signer.keySource()) {
            case CONFIGURED -> "configured";
            case DERIVED_FROM_AUDIT_SECRET -> "audit_derived";
            case REFUSED -> "unsafe_secret";
            case NONE -> "no_secret";
        };
    }

    @Override
    public String key() {
        return "a2aDelegation";
    }

    /** Where the session hop budget is counted; none set reads as this pod's memory. */
    private com.dvarahq.gateway.core.session.SessionHopBudgetStore hopBudgets;

    public void setHopBudgetStore(com.dvarahq.gateway.core.session.SessionHopBudgetStore hopBudgets) {
        this.hopBudgets = hopBudgets;
    }

    /** The session hop budget's scope: {@code local}, {@code fleet} or {@code split}. */
    public com.dvarahq.gateway.core.session.SessionHopBudgetStore.Scope hopBudgetScope() {
        var store = hopBudgets;
        if (store == null) {
            return com.dvarahq.gateway.core.session.SessionHopBudgetStore.Scope.local();
        }
        try {
            return store.scope();
        } catch (RuntimeException e) {
            return com.dvarahq.gateway.core.session.SessionHopBudgetStore.Scope.local();
        }
    }

    @Override
    public Object value() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("active", active());
        value.put("reason", reason());
        value.put("configuredMode", configuredMode().value());
        value.put("effectiveMode", effectiveMode().value());
        // Local (this pod), fleet (the cluster) or split (the cluster, below its minimum size).
        var scope = hopBudgetScope();
        Map<String, Object> budget = new LinkedHashMap<>();
        budget.put("scope", scope.kind());
        budget.put("clusterSize", scope.clusterSize());
        budget.put("minClusterSize", scope.minClusterSize());
        value.put("hopBudget", budget);
        return value;
    }

    /** The fleet's {@code a2a.delegation.mode}. */
    public com.dvarahq.gateway.core.a2a.A2aDelegationMode configuredMode() {
        return properties.defaults().mode();
    }

    /** The mode this pod runs for the fleet default: {@code off} when it cannot sign. */
    public com.dvarahq.gateway.core.a2a.A2aDelegationMode effectiveMode() {
        return active() ? configuredMode() : com.dvarahq.gateway.core.a2a.A2aDelegationMode.OFF;
    }

    /** Said on gateway-status while the cluster is below the session hop count's minimum size. */
    static final String WARNING_BELOW_QUORUM = "A2A session hop budget: this gateway sees %d of the %d gateways "
            + "a2a.delegation.hop-budget-min-cluster-size asks for, so session hops are not counted here; hardened "
            + "workspaces refuse A2A hops with A2A_DELEGATION_HOP_BUDGET_BELOW_QUORUM until enough gateways are back";

    @Override
    public List<String> warnings() {
        var scope = hopBudgetScope();
        List<String> out = new java.util.ArrayList<>();
        if (com.dvarahq.gateway.core.session.SessionHopBudgetStore.Scope.SPLIT.equals(scope.kind())) {
            out.add(String.format(WARNING_BELOW_QUORUM, scope.clusterSize(), scope.minClusterSize()));
        }
        if (active()) {
            return out;
        }
        String warning = signer.keySource() == A2aDelegationSigner.KeySource.REFUSED
                ? WARNING_UNSAFE_SECRET : WARNING_NO_SECRET;
        // Say plainly that what the configuration asks for is not what runs.
        out.add(configuredMode() == com.dvarahq.gateway.core.a2a.A2aDelegationMode.OFF ? warning
                : warning + " (configured mode: " + configuredMode().value() + ", effective mode: off)");
        return out;
    }
}
