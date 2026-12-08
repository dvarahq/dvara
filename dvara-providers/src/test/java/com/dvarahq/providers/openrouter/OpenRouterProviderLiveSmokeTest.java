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
package com.dvarahq.providers.openrouter;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The live check that certifies the OpenRouter adapter: a chat, a stream that reports usage and a tool call against the
 * real host. It runs only when {@code DVARA_SMOKE_OPENROUTER_API_KEY} and {@code DVARA_SMOKE_OPENROUTER_MODEL} (the model as
 * the host names it, without the routing prefix) are set.
 * {@code DVARA_SMOKE_OPENROUTER_BASE_URL} may point at another deployment. It is skipped otherwise.
 */
@EnabledIfEnvironmentVariable(named = "DVARA_SMOKE_OPENROUTER_API_KEY", matches = ".+")
class OpenRouterProviderLiveSmokeTest {

    private final String model = System.getenv("DVARA_SMOKE_OPENROUTER_MODEL");
    private final OpenRouterProvider provider = new OpenRouterProvider(
            (SecretProvider) key -> Optional.ofNullable(System.getenv("DVARA_SMOKE_OPENROUTER_API_KEY")),
            Optional.ofNullable(System.getenv("DVARA_SMOKE_OPENROUTER_BASE_URL")).filter(s -> !s.isBlank()).orElse("https://openrouter.ai/api/v1"));

    @Test
    void chat() {
        ChatResponse response = provider.chat(request().build());
        assertThat(response.getChoices().get(0).getMessage().textContent()).isNotBlank();
        assertThat(response.getUsage().getTotalTokens()).isPositive();
    }

    @Test
    void streamReportsUsage() {
        List<SseChunk> chunks = new ArrayList<>();
        provider.streamChat(request().stream(true).build()).forEachRemaining(chunks::add);
        assertThat(chunks).anySatisfy(c -> assertThat(c.getUsage()).isNotNull());
    }

    @Test
    void toolCall() {
        ChatResponse response = provider.chat(ChatRequest.builder().model("openrouter/" + model)
                .messages(List.of(MultimodalMessage.user("What is the weather in Paris? Use the tool.")))
                .tools(List.of(ToolDefinition.builder().name("get_weather").description("Get the weather for a city")
                        .parameters(Map.of("type", "object", "properties", Map.of("city", Map.of("type", "string")),
                                "required", List.of("city"))).build()))
                .build());
        assertThat(response.getChoices().get(0).getMessage().getToolCalls()).isNotEmpty();
    }

    private ChatRequest.ChatRequestBuilder request() {
        return ChatRequest.builder().model("openrouter/" + model).messages(List.of(MultimodalMessage.user("Say hi.")))
                .maxTokens(32);
    }
}
