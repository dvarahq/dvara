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
package com.dvarahq.a2a.core.runtime;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.runtime.A2aAgentRuntime;
import com.dvarahq.gateway.core.a2a.runtime.A2aRuntimeType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** When the gateway may call a runtime agent. */
class A2aRuntimesTest {

    private static A2aAgent runtimeAgent(String target) {
        return A2aAgent.builder().agentId("support")
                .runtime(A2aAgentRuntime.builder().type(A2aRuntimeType.LANGGRAPH).target(target).build()).build();
    }

    @Test
    void anA2aPeerIsNeverRefused() {
        A2aAgent peer = A2aAgent.builder().agentId("peer").build();

        assertThat(A2aRuntimes.disabled().refusal(peer)).isNull();
        assertThat(A2aRuntimes.standard(true).refusal(peer)).isNull();
    }

    @Test
    void offRefusesEveryRuntimeAgent() {
        assertThat(A2aRuntimes.standard(false).refusal(runtimeAgent("a")))
                .extracting(A2aRuntimes.Refusal::code).isEqualTo(A2aRuntimes.DISABLED_CODE);
        assertThat(A2aRuntimes.orDisabled(null).enabled()).isFalse();
    }

    @Test
    void onLetsAGoodSettingThroughToItsAdapter() {
        A2aRuntimes runtimes = A2aRuntimes.standard(true);

        assertThat(runtimes.refusal(runtimeAgent("a"))).isNull();
        assertThat(runtimes.adapter(runtimeAgent("a"))).isInstanceOf(LangGraphRuntimeAdapter.class);
    }

    @Test
    void aBrokenSettingOrAMissingAdapterIsAConfigurationRefusal() {
        assertThat(A2aRuntimes.standard(true).refusal(runtimeAgent(" ")))
                .extracting(A2aRuntimes.Refusal::code).isEqualTo(A2aRuntimes.CONFIG_INVALID_CODE);
        A2aRuntimes none = new A2aRuntimes(true, List.of());
        assertThat(none.refusal(runtimeAgent("a"))).extracting(A2aRuntimes.Refusal::message).asString()
                .contains("no adapter");
        assertThatThrownBy(() -> none.adapter(runtimeAgent("a"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void twoAdaptersForOneRuntimeAreAWiringError() {
        assertThatThrownBy(() -> new A2aRuntimes(true,
                List.of(new LangGraphRuntimeAdapter(), new LangGraphRuntimeAdapter())))
                .isInstanceOf(IllegalStateException.class);
    }
}
