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
package com.dvarahq.providers.compatible;

import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.assertj.core.api.Assertions.assertThat;

/** The known OpenAI-compatible hosts a named instance may name instead of writing out its base URL. */
class CompatiblePresetTest {

    @Test
    void theFivePresetsInOrder() {
        assertThat(CompatiblePreset.ids()).containsExactly("vllm", "nvidia-nim", "together", "fireworks", "openrouter");
    }

    @Test
    void foundByNameIgnoringCaseAndSpace() {
        assertThat(CompatiblePreset.of(" Together ")).contains(CompatiblePreset.TOGETHER);
        assertThat(CompatiblePreset.of("NVIDIA-NIM")).contains(CompatiblePreset.NVIDIA_NIM);
        assertThat(CompatiblePreset.of("groq")).isEmpty();
        assertThat(CompatiblePreset.of("")).isEmpty();
        assertThat(CompatiblePreset.of(null)).isEmpty();
    }

    @Test
    void aSelfHostedServerHasNoDefaultAddress() {
        assertThat(CompatiblePreset.VLLM.defaultBaseUrl()).isEmpty();
    }

    @Test
    void everyHostedPresetIsHttpsAndNamesAnApiRoot() {
        for (CompatiblePreset preset : CompatiblePreset.values()) {
            preset.defaultBaseUrl().ifPresent(url -> {
                assertThat(url).startsWith("https://");
                assertThat(url).doesNotEndWith("/");
                assertThat(url).doesNotEndWith("/chat/completions");
            });
        }
        assertThat(CompatiblePreset.TOGETHER.defaultBaseUrl()).contains("https://api.together.xyz/v1");
        assertThat(CompatiblePreset.FIREWORKS.defaultBaseUrl()).contains("https://api.fireworks.ai/inference/v1");
        assertThat(CompatiblePreset.OPENROUTER.defaultBaseUrl()).contains("https://openrouter.ai/api/v1");
        assertThat(CompatiblePreset.NVIDIA_NIM.defaultBaseUrl()).contains("https://integrate.api.nvidia.com/v1");
    }

    @Test
    void namesAreUnique() {
        assertThat(new HashSet<>(CompatiblePreset.ids())).hasSize(CompatiblePreset.values().length);
    }
}
