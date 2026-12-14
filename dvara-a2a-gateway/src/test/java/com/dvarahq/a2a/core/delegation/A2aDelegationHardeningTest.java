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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationCycleRule;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Hardening of the delegation guard, one nested class per item of the issue. */
class A2aDelegationHardeningTest {

    private static final String WS = "acme-travel";
    private static final String GOOD_SECRET = "a-real-delegation-secret-0123456789abcdef";

    // ------------------------------------------------------------------ 1. placeholder and short secrets

    @Nested
    class PlaceholderAndShortSecrets {

        /** The control plane's and the gateway's shipped default: a derived key from it is a key anyone can compute. */
        @Test
        void theShippedAuditDefaultGivesNoKey() {
            A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets(null, "default-dev-secret-change-in-production");

            assertThat(signer.available()).isFalse();
            assertThat(signer.keySource()).isEqualTo(A2aDelegationSigner.KeySource.REFUSED);
            assertThat(signer.refusal()).contains("dvara.audit.hmac-secret").contains("placeholder")
                    .doesNotContain("default-dev-secret-change-in-production");
        }

        @Test
        void everyPublishedPlaceholderAndAShortSecretAreRefused() {
            for (String placeholder : A2aDelegationSigner.PUBLISHED_PLACEHOLDERS) {
                assertThat(A2aDelegationSigner.fromSecrets(placeholder, null).keySource())
                        .as(placeholder).isEqualTo(A2aDelegationSigner.KeySource.REFUSED);
            }
            A2aDelegationSigner shortOne = A2aDelegationSigner.fromSecrets("only-31-bytes-long-0123456789ab", null);
            assertThat(shortOne.available()).isFalse();
            assertThat(shortOne.refusal()).isEqualTo("dvara.a2a.delegation.signing-secret is shorter than 32 bytes");
            assertThat(A2aDelegationSigner.fromSecrets("exactly-32-bytes-long-0123456789", null).available()).isTrue();
        }

        /** A production-class profile refuses to start; a dev one runs the guard as off. */
        @Test
        void aProductionProfileRefusesToStartAndADevOneRunsTheGuardOff() {
            assertThatThrownBy(() -> A2aDelegationSigner.forStartup(null, "default-dev-secret-change-in-production",
                    new String[]{"production"}))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Refusing to start: dvara.audit.hmac-secret is a placeholder");

            A2aDelegationSigner dev = A2aDelegationSigner.forStartup(null, "default-dev-secret-change-in-production",
                    new String[]{"dev"});
            A2aDelegationSigner none = A2aDelegationSigner.forStartup(null, "short", new String[0]);
            A2aDelegation delegation = new A2aDelegation(dev, new A2aDelegationProperties(), mock(A2aAuditWriter.class));

            assertThat(dev.available()).isFalse();
            assertThat(none.available()).as("no profile is Spring's default, a dev one").isFalse();
            assertThat(delegation.mode(WS)).isEqualTo(A2aDelegationMode.OFF);
            assertThat(A2aDelegationSigner.forStartup(null, GOOD_SECRET, new String[]{"production"}).available())
                    .isTrue();
        }
    }

    // ------------------------------------------------------------------ requested and effective mode agree

    @Nested
    class RequestedAndEffectiveMode {

        /** No secret at all: the guard's own check refuses a production start, not only the audit secret's. */
        @Test
        void aProductionStartWithNoSecretIsRefusedUnlessTheGuardIsAskedToBeOff() {
            assertThatThrownBy(() -> A2aDelegationSigner.forStartup(null, null, new String[]{"production"}))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Refusing to start: a2a.delegation.mode is enforce")
                    .hasMessageContaining("a2a.delegation.mode=off");
            assertThatThrownBy(() -> A2aDelegationSigner.forStartup(" ", "", new String[]{"production"},
                    A2aDelegationMode.OBSERVE)).hasMessageStartingWith("Refusing to start: a2a.delegation.mode is observe");

            assertThat(A2aDelegationSigner.forStartup(null, null, new String[]{"production"}, A2aDelegationMode.OFF)
                    .available()).as("asked to be off: nothing to refuse").isFalse();
            assertThat(A2aDelegationSigner.forStartup(null, null, new String[]{"dev"}).available())
                    .as("a dev profile runs the guard off").isFalse();
        }

        @Test
        void theStatusSaysWhichModeIsAskedForAndWhichRuns() {
            A2aDelegationProperties observe = new A2aDelegationProperties();
            observe.setMode(A2aDelegationMode.OBSERVE);

            A2aDelegationGuardStatus signing = new A2aDelegationGuardStatus(
                    A2aDelegationSigner.fromSecrets(GOOD_SECRET, null), observe, null);
            A2aDelegationGuardStatus keyless = new A2aDelegationGuardStatus(
                    A2aDelegationSigner.fromSecrets(null, "default-dev-secret-change-in-production"), observe, null);

            assertThat(signing.value()).isEqualTo(java.util.Map.of("active", true, "reason", "configured",
                    "configuredMode", "observe", "effectiveMode", "observe", "hopBudget", java.util.Map.of("scope", "local", "clusterSize", 1, "minClusterSize", 0)));
            assertThat(keyless.value()).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("configuredMode", "observe").containsEntry("effectiveMode", "off");
            assertThat(keyless.warnings()).singleElement().asString()
                    .contains("(configured mode: observe, effective mode: off)")
                    .doesNotContain("default-dev-secret-change-in-production");
        }

        @Test
        void aFleetAskedToBeOffIsNotWarnedAboutADifference() {
            A2aDelegationProperties off = new A2aDelegationProperties();
            off.setMode(A2aDelegationMode.OFF);

            A2aDelegationGuardStatus status = new A2aDelegationGuardStatus(A2aDelegationSigner.fromSecrets(null, null),
                    off, null);

            assertThat(status.value()).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("configuredMode", "off").containsEntry("effectiveMode", "off");
            assertThat(status.warnings()).singleElement().asString().doesNotContain("configured mode");
        }
    }

    // ------------------------------------------------------------------ 2. the binding lookup no longer fails open

    @Nested
    class BindingLookupFailure {

        private final A2aApiKeyBindingRepository bindings = mock(A2aApiKeyBindingRepository.class);
        private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
        private final A2aDelegationProperties properties = new A2aDelegationProperties();
        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private A2aDelegation delegation;

        @BeforeEach
        void setUp() {
            delegation = new A2aDelegation(A2aDelegationSigner.fromSecrets(GOOD_SECRET, null), properties,
                    mock(A2aAuditWriter.class));
            delegation.setMeterRegistry(meters);
            delegation.setCallerAgents(new A2aCallerAgents(bindings, agents));
            when(bindings.findByApiKeyId(any())).thenThrow(new IllegalStateException("bundle section unreadable"));
        }

        private double failures() {
            var counter = meters.find("dvara_a2a_delegation_binding_lookup_failed_total").tag("workspace", WS)
                    .counter();
            return counter == null ? 0 : counter.count();
        }

        @Test
        void withRequireChainForAgentsTheHopIsRefusedAs503() {
            properties.setRequireChainForAgents(true);

            Optional<A2aResponse> refused = delegation.admit(hop("k-budget", null));

            assertThat(refused).isPresent();
            assertThat(refused.get().getHttpStatus()).isEqualTo(503);
            assertThat(refused.get().getErrorCode()).isEqualTo("A2A_DELEGATION_BINDING_UNAVAILABLE");
            assertThat(failures()).isEqualTo(1);
        }

        @Test
        void otherwiseTheHopGoesOnAsAnUnboundKeysAndIsCounted() {
            A2aRequest request = hop("k-budget", null);

            assertThat(delegation.admit(request)).isEmpty();
            assertThat(request.getBoundAgentId()).isNull();
            assertThat(failures()).isEqualTo(1);
        }
    }

    // ------------------------------------------------------------------ 3. "guard off" is visible

    @Nested
    class GuardOffIsVisible {

        @Test
        void withNoSecretTheStatusBlockWarnsAndTheGaugeIsZero() {
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            A2aDelegationGuardStatus status = new A2aDelegationGuardStatus(
                    A2aDelegationSigner.fromSecrets(null, null), meters);

            assertThat(status.key()).isEqualTo("a2aDelegation");
            assertThat(status.value()).isEqualTo(java.util.Map.of("active", false, "reason", "no_secret",
                    "configuredMode", "enforce", "effectiveMode", "off", "hopBudget", java.util.Map.of("scope", "local", "clusterSize", 1, "minClusterSize", 0)));
            assertThat(status.warnings()).singleElement().asString().startsWith("A2A delegation guard is OFF")
                    .endsWith("(configured mode: enforce, effective mode: off)");
            assertThat(meters.get("dvara_a2a_delegation_guard_active").tag("reason", "no_secret").gauge().value())
                    .isZero();
        }

        @Test
        void withAnUnsafeSecretTheReasonSaysSo() {
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            A2aDelegationGuardStatus status = new A2aDelegationGuardStatus(
                    A2aDelegationSigner.fromSecrets(null, "default-dev-secret-change-in-production"), meters);

            assertThat(status.reason()).isEqualTo("unsafe_secret");
            assertThat(status.warnings()).singleElement().asString().contains("placeholder");
            assertThat(meters.get("dvara_a2a_delegation_guard_active").tag("reason", "unsafe_secret").gauge().value())
                    .isZero();
        }

        @Test
        void withAKeyTheGaugeIsOneAndThereIsNoWarning() {
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            A2aDelegationGuardStatus status = new A2aDelegationGuardStatus(
                    A2aDelegationSigner.fromSecrets(null, GOOD_SECRET), meters);

            assertThat(status.warnings()).isEmpty();
            assertThat(meters.get("dvara_a2a_delegation_guard_active").tag("reason", "audit_derived").gauge().value())
                    .isEqualTo(1.0);
        }
    }

    // ------------------------------------------------------------------ 5. the root hop seeds the calling agent

    @Nested
    class RootSeedsTheBoundAgent {

        private final A2aApiKeyBindingRepository bindings = mock(A2aApiKeyBindingRepository.class);
        private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
        private final A2aDelegationProperties properties = new A2aDelegationProperties();
        private final A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets(GOOD_SECRET, null);
        private A2aDelegation delegation;

        @BeforeEach
        void setUp() {
            delegation = new A2aDelegation(signer, properties, mock(A2aAuditWriter.class));
            delegation.setCallerAgents(new A2aCallerAgents(bindings, agents));
            when(bindings.findByApiKeyId(any())).thenReturn(Optional.empty());
            for (String agent : List.of("planner", "budget")) {
                when(bindings.findByApiKeyId("k-" + agent)).thenReturn(
                        Optional.of(new A2aApiKeyBinding("k-" + agent, WS, agent)));
                when(agents.findByAgentIdAndWorkspaceId(agent, WS)).thenReturn(Optional.of(
                        A2aAgent.builder().agentId(agent).workspaceId(WS).status(A2aAgentStatus.ACTIVE).build()));
            }
        }

        /** Planner (its key bound to planner) starts a chain by calling Budget: the chain starts with Planner. */
        @Test
        void aRootHopFromAnAgentBoundKeyStartsTheChainWithThatAgent() {
            A2aRequest toBudget = hop("k-planner", null);
            toBudget.setTargetAgentId("budget");
            toBudget.setSkill("price");
            assertThat(delegation.admit(toBudget)).isEmpty();
            assertThat(delegation.guard(toBudget)).isEmpty();
            delegation.forward(toBudget);

            assertThat(signer.verify(toBudget.getOutboundDelegation()).chain().labels())
                    .containsExactly("planner::", "budget::price");
            assertThat(toBudget.getDelegationDepth()).isEqualTo(2);
            assertThat(A2aDelegation.recordedChain(toBudget)).containsExactly("planner");
        }

        /** So Budget calling Planner back is the first bounce, and the agent rule refuses it there. */
        @Test
        void theFirstBounceIsRefusedUnderTheAgentRule() {
            properties.setCycleRule(A2aDelegationCycleRule.AGENT);
            A2aRequest toBudget = hop("k-planner", null);
            toBudget.setTargetAgentId("budget");
            toBudget.setSkill("price");
            delegation.admit(toBudget);
            delegation.guard(toBudget);
            delegation.forward(toBudget);

            A2aRequest back = hop("k-budget", toBudget.getOutboundDelegation());
            back.setTargetAgentId("planner");
            back.setSkill("itinerary");
            assertThat(delegation.admit(back)).isEmpty();

            assertThat(delegation.guard(back)).get().extracting(A2aResponse::getErrorMessage)
                    .isEqualTo("Delegation cycle: agent planner is already in chain planner → budget.");
        }

        /** A user's key (unbound) starts the chain with the target alone, as before. */
        @Test
        void aRootHopFromAnUnboundKeyIsNotSeeded() {
            A2aRequest toPlanner = hop("k-app", null);
            delegation.admit(toPlanner);
            delegation.guard(toPlanner);
            delegation.forward(toPlanner);

            assertThat(signer.verify(toPlanner.getOutboundDelegation()).chain().labels())
                    .containsExactly("planner::plan");
        }
    }

    private static A2aRequest hop(String keyId, String token) {
        return A2aRequest.builder().workspaceId(WS).apiKeyId(keyId).principal("key").sessionId("trip-42")
                .traceId("tr").targetAgentId("planner").skill("plan").operation("message/send")
                .params(new LinkedHashMap<>()).delegationToken(token).build();
    }
}
