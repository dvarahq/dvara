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

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Each preset against its real host: a chat, a stream with usage, and a tool call. A preset passes this before it is
 * listed as certified.
 *
 * <p>It runs only for a preset whose key and model are given, and is skipped otherwise, so a build without keys is
 * unaffected. For a preset with id {@code together}, set:
 *
 * <pre>
 * DVARA_SMOKE_TOGETHER_API_KEY   the key
 * DVARA_SMOKE_TOGETHER_MODEL     a model that supports tool calls
 * DVARA_SMOKE_TOGETHER_BASE_URL  optional; required for vllm, which has no hosted address
 * </pre>
 *
 * Then run {@code ./mvnw -pl dvara-providers test -Dtest=CompatiblePresetLiveSmokeTest}.
 */
@Tag("live")
class CompatiblePresetLiveSmokeTest {

    @ParameterizedTest
    @EnumSource(CompatiblePreset.class)
    void chatStreamAndToolCall(CompatiblePreset preset) {
        String prefix = "DVARA_SMOKE_" + preset.id().toUpperCase(Locale.ROOT).replace('-', '_') + "_";
        String key = System.getenv(prefix + "API_KEY");
        String model = System.getenv(prefix + "MODEL");
        String baseUrl = Optional.ofNullable(System.getenv(prefix + "BASE_URL"))
                .or(preset::defaultBaseUrl).orElse(null);
        assumeTrue(key != null && !key.isBlank() && model != null && !model.isBlank() && baseUrl != null,
                () -> preset.id() + ": set " + prefix + "API_KEY and " + prefix + "MODEL to run it");

        SecretProvider secrets = k -> Optional.of(key).filter(v -> k.equals("provider." + preset.id() + ".api-key"));
        var provider = new OpenAiCompatibleInstanceProvider(preset.id(), List.of(model), List.of(), secrets, baseUrl,
                RestClient.builder());

        ChatResponse chat = provider.chat(ChatRequest.builder().model(model).maxTokens(16)
                .messages(List.of(MultimodalMessage.user("Reply with the single word: ready"))).build());
        assertThat(chat.getChoices()).isNotEmpty();
        assertThat(chat.getUsage()).as("usage on a chat").isNotNull();

        List<SseChunk> chunks = new ArrayList<>();
        provider.streamChat(ChatRequest.builder().model(model).maxTokens(16).stream(true)
                .messages(List.of(MultimodalMessage.user("Count from 1 to 3"))).build()).forEachRemaining(chunks::add);
        assertThat(chunks).anySatisfy(c -> assertThat(c.getDelta()).isNotBlank());
        assertThat(chunks).as("usage on a stream").anySatisfy(c -> assertThat(c.getUsage()).isNotNull());

        ChatResponse tool = provider.chat(ChatRequest.builder().model(model).maxTokens(128)
                .messages(List.of(MultimodalMessage.user("What is the weather in Paris? Use the tool.")))
                .tools(List.of(ToolDefinition.builder().name("get_weather").description("Get the weather for a city")
                        .parameters(Map.of("type", "object",
                                "properties", Map.of("city", Map.of("type", "string")),
                                "required", List.of("city"))).build()))
                .build());
        assertThat(tool.getChoices().get(0).getMessage().getToolCalls()).as("a tool call").isNotEmpty();
    }
}
