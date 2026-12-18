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
package com.dvarahq.mcp.core.sync;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class McpUnpinnedServerSettingsTest {

    @Test
    void offWhenUnsetOrOff() {
        assertThat(McpUnpinnedServerSettings.enabled(null)).isFalse();
        assertThat(McpUnpinnedServerSettings.enabled(Map.of())).isFalse();
        assertThat(McpUnpinnedServerSettings.enabled(Map.of(McpUnpinnedServerSettings.KEY, "false"))).isFalse();
        assertThat(McpUnpinnedServerSettings.enabled(Map.of(McpUnpinnedServerSettings.KEY, false))).isFalse();
        assertThat(McpUnpinnedServerSettings.enabled(Map.of(McpUnpinnedServerSettings.KEY, " "))).isFalse();
    }

    @Test
    void onWhenTrue() {
        assertThat(McpUnpinnedServerSettings.enabled(Map.of(McpUnpinnedServerSettings.KEY, "true"))).isTrue();
        assertThat(McpUnpinnedServerSettings.enabled(Map.of(McpUnpinnedServerSettings.KEY, true))).isTrue();
        assertThat(McpUnpinnedServerSettings.enabled(Map.of(McpUnpinnedServerSettings.KEY, "On"))).isTrue();
    }

    /** A value nobody can read never lets an unpinned server run. */
    @Test
    void anUnreadableValueReadsAsOn() {
        Map<String, Object> settings = new HashMap<>();
        settings.put(McpUnpinnedServerSettings.KEY, "maybe");
        assertThat(McpUnpinnedServerSettings.enabled(settings)).isTrue();
    }

    @Test
    void writersStoreTrueOrNoKey() {
        assertThat(McpUnpinnedServerSettings.canonical("yes")).isEqualTo("true");
        assertThat(McpUnpinnedServerSettings.canonical(Boolean.TRUE)).isEqualTo("true");
        assertThat(McpUnpinnedServerSettings.canonical("off")).isNull();
        assertThat(McpUnpinnedServerSettings.canonical(null)).isNull();
    }

    @Test
    void onlyTrueOrFalseMayBeSaved() {
        assertThat(McpUnpinnedServerSettings.problems("true")).isEmpty();
        assertThat(McpUnpinnedServerSettings.problems(false)).isEmpty();
        assertThat(McpUnpinnedServerSettings.problems("maybe")).singleElement().asString()
                .contains(McpUnpinnedServerSettings.KEY).contains("'maybe'");
    }
}
