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

import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * {@code dvara_a2a_delegation_refused_total} labels a refusal by what happened. In observe mode an invalid
 * chain is still refused (403, fail closed), but it was counted as {@code mode="observe"}, which the metrics docs define
 * as "would refuse", while its audit event said {@code observed: false}. A dashboard alerting on {@code enforce} missed
 * real 403s in observe workspaces.
 */
class A2aDelegationRefusalMetricTest {

    @Test
    void anInvalidChainRefusedInAnObserveWorkspaceIsCountedAsEnforce() {
        A2aDelegationProperties properties = new A2aDelegationProperties();
        properties.setMode(A2aDelegationMode.OBSERVE);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        A2aDelegation delegation = new A2aDelegation(
                A2aDelegationSigner.fromSecrets("refusal-metric-delegation-key-0123456789", null), properties,
                mock(A2aAuditWriter.class));
        delegation.setMeterRegistry(meters);
        String forged = A2aDelegationSigner.fromSecrets("another-install-key-0123456789abcdef", null)
                .sign(com.dvarahq.gateway.core.a2a.A2aDelegationChain.root("acme-travel", "trip-42",
                        com.dvarahq.gateway.core.a2a.A2aDelegationChain.Hop.of("planner", "plan"),
                        java.time.Instant.now().getEpochSecond(), 900));

        Optional<A2aResponse> refused = delegation.admit(A2aRequest.builder().workspaceId("acme-travel")
                .sessionId("trip-42").targetAgentId("budget").skill("price").operation("message/send")
                .params(new LinkedHashMap<>()).delegationToken(forged).build());

        assertThat(refused).get().extracting(A2aResponse::getHttpStatus).isEqualTo(403);
        assertThat(meters.find("dvara_a2a_delegation_refused_total").tag("reason", "chain_invalid")
                .tag("mode", "enforce").counter()).as("a real refusal").isNotNull()
                .extracting(c -> c.count()).isEqualTo(1.0);
        assertThat(meters.find("dvara_a2a_delegation_refused_total").tag("mode", "observe").counter())
                .as("not a would-refuse").isNull();
    }
}
