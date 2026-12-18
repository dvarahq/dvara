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
package com.dvarahq.providers.perplexity;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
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
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Perplexity against a stub of its API: routing, a chat, a stream that reports usage and a tool call, each sent with
 * the key as a bearer header and the routing prefix removed from the model. The tool call checks only that the adapter
 * passes tools through: it declares no tool calls, so a route never sends it one. The chat and the stream against the
 * real host are {@code PerplexityProviderLiveSmokeTest}, which runs only when a key is given.
 */
class PerplexityProviderTest {

    private static final String BASE_URL = "https://api.perplexity.ai";

    private static final String ANSWER = """
            {"id":"c1","object":"chat.completion","created":1,"model":"m",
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

    private MockRestServiceServer server;
    private PerplexityProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = key -> Optional.of("key-perplexity").filter(k -> key.equals("provider.perplexity.api-key"));
        provider = new PerplexityProvider(secrets, BASE_URL, builder);
    }

    @Test
    void claimsItsPrefixedModelsOnly() {
        assertThat(provider.name()).isEqualTo("perplexity");
        assertThat(provider.supports(request("perplexity/some-model").build())).isTrue();
        assertThat(provider.supports(request("gpt-4o").build())).isFalse();
    }

    @Test
    void chat() {
        server.expect(requestTo(BASE_URL + "/chat/completions"))
                .andExpect(header("Authorization", "Bearer key-perplexity"))
                .andExpect(jsonPath("$.model").value("some-model"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(request("perplexity/some-model").build());

        server.verify();
        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("hi");
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(4);
    }

    @Test
    void streamReportsUsage() {
        server.expect(requestTo(BASE_URL + "/chat/completions"))
                .andExpect(header("Authorization", "Bearer key-perplexity"))
                .andExpect(jsonPath("$.stream").value(true))
                .andExpect(jsonPath("$.stream_options.include_usage").value(true))
                .andRespond(withSuccess(STREAM, MediaType.TEXT_EVENT_STREAM));

        List<SseChunk> chunks = new ArrayList<>();
        provider.streamChat(request("perplexity/some-model").stream(true).build()).forEachRemaining(chunks::add);

        server.verify();
        assertThat(chunks).extracting(SseChunk::getDelta).contains("Hel", "lo");
        assertThat(chunks).anySatisfy(c -> assertThat(c.getUsage()).isNotNull()
                .satisfies(u -> assertThat(u.getTotalTokens()).isEqualTo(5)));
    }

    @Test
    void toolCall() {
        server.expect(requestTo(BASE_URL + "/chat/completions"))
                .andExpect(jsonPath("$.tools[0].function.name").value("get_weather"))
                .andRespond(withSuccess(TOOL_ANSWER, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(request("perplexity/some-model")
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
    void listedModelsCarryTheRoutingPrefix() {
        server.expect(requestTo(BASE_URL + "/models"))
                .andRespond(withSuccess("""
                        {"object":"list","data":[{"id":"some-model","object":"model","created":1,"owned_by":"x"}]}
                        """, MediaType.APPLICATION_JSON));

        assertThat(provider.listModels()).extracting(m -> m.id())
                .containsExactly("perplexity/some-model", PerplexityProvider.SEARCH_MODEL,
                        "perplexity/pplx-decider-latest", "perplexity/pplx-decider-v1.3",
                        "perplexity/pplx-decider-flash-v1.3", "perplexity/guardian-1-decider");
    }

    private static ChatRequest.ChatRequestBuilder request(String model) {
        return ChatRequest.builder().model(model).messages(List.of(MultimodalMessage.user("hi")));
    }
}
