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

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The OpenAI-compatible presets were removed: each of those hosts is a provider of its own now. A configuration that
 * still sets {@code preset} on a named instance gets one plain line saying so, naming the provider that replaced it
 * and the environment variables that switch it on.
 */
public final class RemovedPresets {

    /** Each removed preset, and how its own provider is switched on. */
    private static final Map<String, String> ADAPTERS = Map.of(
            "vllm", "vllm is now a provider of its own: set VLLM_BASE_URL and VLLM_API_KEY (or VLLM_ENABLED=true) "
                    + "and route models as vllm/<model>",
            "nvidia-nim", "nvidia-nim is now a provider of its own: set NVIDIA_API_KEY (or NVIDIA_ENABLED=true) and "
                    + "route models as nim/<model>",
            "together", "together is now a provider of its own: set TOGETHER_API_KEY (or TOGETHER_ENABLED=true) and "
                    + "route models as together/<model>",
            "fireworks", "fireworks is now a provider of its own: set FIREWORKS_API_KEY (or FIREWORKS_ENABLED=true) "
                    + "and route models as fireworks/<model>",
            "openrouter", "openrouter is now a provider of its own: set OPENROUTER_API_KEY (or OPENROUTER_ENABLED=true)"
                    + " and route models as openrouter/<model>");

    private RemovedPresets() {
    }

    /**
     * The line for an instance that still sets {@code preset}, or empty when it sets none.
     *
     * @param where  the setting's location, for example {@code providers[0].preset}
     * @param preset the value it sets
     */
    public static Optional<String> notice(String where, String preset) {
        if (preset == null || preset.isBlank()) {
            return Optional.empty();
        }
        String id = preset.strip().toLowerCase(Locale.ROOT);
        return Optional.of(where + ": presets were removed. " + adapter(id)
                .map(a -> a + ", or give this instance its own base URL.")
                .orElse("Give this instance its own base URL."));
    }

    /** How the provider that replaced a preset of this name is switched on, if one did. */
    public static Optional<String> adapter(String name) {
        return Optional.ofNullable(name == null ? null : ADAPTERS.get(name.strip().toLowerCase(Locale.ROOT)));
    }
}
