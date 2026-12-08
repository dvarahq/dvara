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
package com.dvarahq.autoconfigure;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RemovedPresetsTest {

    @Test
    void eachRemovedPresetNamesItsProviderAndVariables() {
        assertThat(RemovedPresets.notice("x.preset", " NVIDIA-NIM ")).hasValue("x.preset: presets were removed. "
                + "nvidia-nim is now a provider of its own: set NVIDIA_API_KEY (or NVIDIA_ENABLED=true) and route "
                + "models as nim/<model>, or give this instance its own base URL.");
        for (String preset : java.util.List.of("vllm", "nvidia-nim", "together", "fireworks", "openrouter")) {
            assertThat(RemovedPresets.adapter(preset)).as(preset).isPresent();
        }
        assertThat(RemovedPresets.notice("x.preset", "vllm")).get().asString().contains("VLLM_BASE_URL");
    }

    @Test
    void anUnknownPresetStillSaysPresetsWereRemoved_andNoneSaysNothing() {
        assertThat(RemovedPresets.notice("x.preset", "acme"))
                .hasValue("x.preset: presets were removed. Give this instance its own base URL.");
        assertThat(RemovedPresets.notice("x.preset", " ")).isEmpty();
        assertThat(RemovedPresets.notice("x.preset", null)).isEmpty();
        assertThat(RemovedPresets.adapter("groq")).isEmpty();
    }
}
