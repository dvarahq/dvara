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
package com.dvarahq.providers.azureai;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Azure AI Foundry against a stub of its inference API: routing, a chat, a stream that reports usage, a tool call,
 * an image, embeddings and an upstream refusal. Each call carries the key in the {@code api-key} header, the
 * {@code api-version} query, and the deployment as the body's model with the routing prefix removed.
 */
class AzureAiProviderTest {

    private static final String BASE_URL = "https://my-resource.services.ai.azure.com/models";
    private static final String CHAT = BASE_URL + "/chat/completions?api-version=2024-05-01-preview";

    private static final String ANSWER = """
            {"id":"c1","object":"chat.completion","created":1,"model":"Mistral-Large-2411",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}
            """;

    private static final String TOOL_ANSWER = """
            {"id":"c2","object":"chat.completion","created":1,"model":"m",
             "choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[
               {"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"Paris\\"}"}}]},
               "finish_reason":"tool_calls"}],
             "usage":{"prompt_tokens":9,"completion_tokens":5,"total_tokens":14}}
            """;

    private static final String STREAM = """
            data: {"id":"s1","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"role":"assistant","content":"Hel"},"finish_reason":null}]}

            data: {"id":"s1","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"content":"lo"},"finish_reason":"stop"}]}

            data: {"id":"s1","object":"chat.completion.chunk","created":1,"model":"m","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}

            data: [DONE]

            """;

    private static final String EMBEDDINGS = """
            {"object":"list","model":"embed-v-4-0",
             "data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]},{"object":"embedding","index":1,"embedding":[0.3,0.4]}],
             "usage":{"prompt_tokens":4,"total_tokens":4}}
            """;

    private MockRestServiceServer server;
    private AzureAiProvider provider;
    private RestClient.Builder builder;
    private SecretProvider secrets;

    @BeforeEach
    void setUp() {
        builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        secrets = key -> Optional.of("key-foundry").filter(k -> key.equals("provider.azure-ai.api-key"));
        provider = new AzureAiProvider(secrets, BASE_URL, null, builder);
    }

    @Test
    void claimsItsPrefixedModelsOnly_notAzureOpenAisOrOpenAis() {
        assertThat(provider.name()).isEqualTo("azure-ai");
        assertThat(provider.supports(request("azure-ai/Mistral-Large-2411").build())).isTrue();
        assertThat(provider.supports(request("azure/gpt-4o").build())).isFalse();
        assertThat(provider.supports(request("gpt-4o").build())).isFalse();
        assertThat(provider.supportsEmbedding("azure-ai/embed-v-4-0")).isTrue();
        assertThat(provider.supportsEmbedding("azure-ai/")).isFalse();
        assertThat(provider.supportsEmbedding("text-embedding-3-small")).isFalse();
    }

    @Test
    void chatSendsTheKeyTheApiVersionAndTheDeploymentAsTheModel() {
        server.expect(requestTo(CHAT))
                .andExpect(header("api-key", "key-foundry"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(jsonPath("$.model").value("Mistral-Large-2411"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(request("azure-ai/Mistral-Large-2411").build());

        server.verify();
        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("hi");
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(4);
    }

    @Test
    void aConfiguredApiVersionIsSentInsteadOfTheDefault() {
        AzureAiProvider custom = new AzureAiProvider(secrets, BASE_URL, " 2025-05-01 ", builder);
        assertThat(custom.apiVersion()).isEqualTo("2025-05-01");
        server.expect(requestTo(BASE_URL + "/chat/completions?api-version=2025-05-01"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        custom.chat(request("azure-ai/Llama-3.3-70B-Instruct").build());

        server.verify();
    }

    @Test
    void streamReportsUsage() {
        server.expect(requestTo(CHAT))
                .andExpect(jsonPath("$.stream").value(true))
                .andExpect(jsonPath("$.stream_options.include_usage").value(true))
                .andRespond(withSuccess(STREAM, MediaType.TEXT_EVENT_STREAM));

        List<SseChunk> chunks = new ArrayList<>();
        provider.streamChat(request("azure-ai/Mistral-Large-2411").stream(true).build()).forEachRemaining(chunks::add);

        server.verify();
        assertThat(chunks).extracting(SseChunk::getDelta).contains("Hel", "lo");
        assertThat(chunks).anySatisfy(c -> assertThat(c.getUsage()).isNotNull()
                .satisfies(u -> assertThat(u.getTotalTokens()).isEqualTo(5)));
    }

    @Test
    void toolCall() {
        server.expect(requestTo(CHAT))
                .andExpect(jsonPath("$.tools[0].function.name").value("get_weather"))
                .andRespond(withSuccess(TOOL_ANSWER, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(request("azure-ai/Mistral-Large-2411")
                .tools(List.of(ToolDefinition.builder().name("get_weather").description("Get weather")
                        .parameters(Map.of("type", "object")).build()))
                .build());

        server.verify();
        var calls = response.getChoices().get(0).getMessage().getToolCalls();
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).getName()).isEqualTo("get_weather");
        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("tool_calls");
    }

    @Test
    void anImageIsSentAsAnImageUrlPart() {
        server.expect(requestTo(CHAT))
                .andExpect(jsonPath("$.messages[0].content[1].type").value("image_url"))
                .andExpect(jsonPath("$.messages[0].content[1].image_url.url").value("https://example.com/cat.png"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        MultimodalMessage message = MultimodalMessage.builder().role("user").content(List.of(
                new ContentBlock.TextBlock("what is this?"),
                new ContentBlock.ImageBlock(ContentBlock.ImageBlock.URL_MEDIA_TYPE, "https://example.com/cat.png", null))).build();
        provider.chat(ChatRequest.builder().model("azure-ai/Llama-3.2-90B-Vision-Instruct")
                .messages(List.of(message)).build());

        server.verify();
    }

    @Test
    void embeddingsGoToTheEmbeddingsPathWithTheDeploymentAsTheModel() {
        server.expect(requestTo(BASE_URL + "/embeddings?api-version=2024-05-01-preview"))
                .andExpect(header("api-key", "key-foundry"))
                .andExpect(jsonPath("$.model").value("embed-v-4-0"))
                .andExpect(jsonPath("$.input[1]").value("b"))
                .andExpect(jsonPath("$.dimensions").value(256))
                .andRespond(withSuccess(EMBEDDINGS, MediaType.APPLICATION_JSON));

        EmbeddingResponse response = provider.embed(EmbeddingRequest.builder()
                .model("azure-ai/embed-v-4-0").input(List.of("a", "b")).dimensions(256).build());

        server.verify();
        assertThat(response.getModel()).isEqualTo("azure-ai/embed-v-4-0");
        assertThat(response.getData()).hasSize(2);
        assertThat(response.getData().get(1).getEmbedding()).containsExactly(0.3, 0.4);
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(4);
    }

    @Test
    void anUpstreamRefusalOfAnEmbeddingReachesTheCaller() {
        server.expect(requestTo(BASE_URL + "/embeddings?api-version=2024-05-01-preview"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":\"OperationNotSupported\",\"message\":\"not an embeddings model\"}}"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> provider.embed(EmbeddingRequest.builder()
                        .model("azure-ai/Mistral-Large-2411").input("a").build()))
                .hasMessageContaining("not an embeddings model");
        server.verify();
    }

    @Test
    void declaresStreamingToolsVisionAndNoBatch() {
        var caps = provider.capabilities();
        assertThat(caps.supportsStreaming()).isTrue();
        assertThat(caps.supportsVision()).isTrue();
        assertThat(caps.supportsToolCalls()).isTrue();
        assertThat(caps.supportsBatch()).isFalse();
        assertThat(provider.listModels()).isEmpty();
    }

    private static ChatRequest.ChatRequestBuilder request(String model) {
        return ChatRequest.builder().model(model).messages(List.of(MultimodalMessage.user("hi")));
    }
}
