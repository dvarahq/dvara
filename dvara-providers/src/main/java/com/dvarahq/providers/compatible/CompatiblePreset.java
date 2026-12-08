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

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * A known OpenAI-compatible host. A named instance may name one with {@code preset}, so that its base URL need not be
 * written out.
 *
 * <p>A preset fills in what is the same for every customer of that host: the API root of the hosted service. It does
 * not change the adapter, the key header ({@code Authorization: Bearer}) or the capabilities an instance declares:
 * every preset runs on {@link OpenAiCompatibleInstanceProvider} exactly as an instance without one does. A host's own
 * quirks, such as a request field it refuses, are set per instance with {@code drop_fields}.
 *
 * <p>A self-hosted server (vLLM, or NVIDIA NIM run in your own cluster) has no fixed address, so its {@code base_url}
 * is still required; for NVIDIA NIM the preset's address is NVIDIA's hosted API.
 */
public enum CompatiblePreset {

    /** A vLLM server you run. Self-hosted, so it has no default address. */
    VLLM("vllm", null),

    /** NVIDIA NIM. The default is NVIDIA's hosted API; a NIM run in your own cluster sets its own base URL. */
    NVIDIA_NIM("nvidia-nim", "https://integrate.api.nvidia.com/v1"),

    /** Together AI. */
    TOGETHER("together", "https://api.together.xyz/v1"),

    /** Fireworks AI. */
    FIREWORKS("fireworks", "https://api.fireworks.ai/inference/v1"),

    /** OpenRouter. */
    OPENROUTER("openrouter", "https://openrouter.ai/api/v1");

    private final String id;
    private final String defaultBaseUrl;

    CompatiblePreset(String id, String defaultBaseUrl) {
        this.id = id;
        this.defaultBaseUrl = defaultBaseUrl;
    }

    /** The name written in configuration, for example {@code together}. */
    public String id() {
        return id;
    }

    /** The hosted API root, or empty for a self-hosted server whose address the instance must give. */
    public Optional<String> defaultBaseUrl() {
        return Optional.ofNullable(defaultBaseUrl);
    }

    /** The preset with this configuration name, ignoring case and surrounding space. */
    public static Optional<CompatiblePreset> of(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String wanted = id.strip().toLowerCase(Locale.ROOT);
        return Arrays.stream(values()).filter(p -> p.id.equals(wanted)).findFirst();
    }

    /** Every preset's configuration name, in declaration order, for a message that lists them. */
    public static List<String> ids() {
        return Arrays.stream(values()).map(CompatiblePreset::id).toList();
    }
}
