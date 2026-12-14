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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aPolicyWarning;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class A2aPolicyFilterTest {

    private final A2aPolicyEngine engine = mock(A2aPolicyEngine.class);
    private final A2aPolicyFilter filter = new A2aPolicyFilter(engine);
    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();
    private final A2aRequest request = A2aRequest.builder()
            .workspaceId("t1").sourceAgentId("a").targetAgentId("b").skill("s").build();

    @Test
    void deny_returns403() {
        when(engine.evaluate(any())).thenReturn(A2aPolicyDecision.deny("not allowed"));
        A2aResponse response = filter.filter(request, terminal);
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_POLICY_DENIED");
        assertThat(request.getPolicyDecision()).isEqualTo("DENY");
    }

    @Test
    void allow_proceeds() {
        when(engine.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
        assertThat(filter.filter(request, terminal).getHttpStatus()).isEqualTo(200);
        assertThat(request.getPolicyDecision()).isEqualTo("ALLOW");
    }

    @Test
    void warn_proceeds_andStampsWarn() {
        when(engine.evaluate(any())).thenReturn(A2aPolicyDecision.allowWithWarnings(
                List.of(new A2aPolicyWarning("WARN", "audited", "p1", "rule-0"))));
        assertThat(filter.filter(request, terminal).getHttpStatus()).isEqualTo(200);
        assertThat(request.getPolicyDecision()).isEqualTo("WARN");
    }

    @Test
    void evaluationFailure_failsClosed() {
        when(engine.evaluate(any())).thenThrow(new RuntimeException("boom"));
        A2aResponse response = filter.filter(request, terminal);
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_POLICY_ERROR");
    }
}
