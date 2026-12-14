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
package com.dvarahq.providers.vertexai;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.AnthropicMessagesBody;
import com.dvarahq.core.model.AnthropicPassthrough;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Anthropic's models on Vertex AI: Anthropic's Messages API, sent to a project and location with a Google access
 * token, the model in the path and the version in the body. One stub stands in for Google's token endpoint, another
 * for Vertex AI.
 */
class VertexAnthropicProviderTest {

    static final TestKeys KEYS = new TestKeys();
    static final String TOKEN_URL = "https://oauth2.test/token";
    static final String BASE = "https://us-east5-aiplatform.googleapis.com";
    static final String MODELS = BASE + "/v1/projects/my-project/locations/us-east5/publishers/anthropic/models/";
    static final String MODEL = "claude-sonnet-4-5@20250929";

    private MockRestServiceServer google;
    private MockRestServiceServer vertex;
    private VertexAnthropicProvider provider;

    @BeforeEach
    void setUp() {
        VertexAiProvider.Settings settings = new VertexAiProvider.Settings("my-project", "us-east5", null, null, TOKEN_URL);
        RestClient.Builder tokenBuilder = RestClient.builder();
        google = MockRestServiceServer.bindTo(tokenBuilder).build();
        RestClient.Builder vertexBuilder = RestClient.builder().baseUrl(VertexAiProvider.baseUrl(settings));
        vertex = MockRestServiceServer.bindTo(vertexBuilder).build();
        SecretProvider secrets = key -> VertexAnthropicProvider.SECRET.equals(key)
                ? Optional.of(KEYS.serviceAccountJson()) : Optional.empty();
        provider = new VertexAnthropicProvider(settings, vertexBuilder.build(),
                new GoogleAccessTokens(tokenBuilder.build(), TOKEN_URL),
                new VertexAiCredentials(secrets, null, VertexAnthropicProvider.SECRET));
    }

    // ---- what it claims ----------------------------------------------------------------------------------------

    @Test
    void itClaimsItsOwnPrefix_notAnthropicsOrGeminiOnVertexNames() {
        assertThat(provider.name()).isEqualTo("vertex-anthropic");
        assertThat(provider.supports(request("vertex-anthropic/" + MODEL))).isTrue();
        assertThat(provider.supports(request("claude-sonnet-4-5"))).as("Anthropic's own API").isFalse();
        assertThat(provider.supports(request("vertex/gemini-2.5-flash"))).as("Gemini on Vertex AI").isFalse();
        assertThat(provider.speaksAnthropicMessages()).as("so the Messages API is sent on as it came").isTrue();
        assertThat(provider.listModels()).isEmpty();
        assertThat(provider.countInputTokens(request("vertex-anthropic/" + MODEL))).isEmpty();
    }

    @Test
    void aProjectIsRequired_andALocationMustBeOne() {
        assertThatIllegalArgumentException().isThrownBy(() -> new VertexAnthropicProvider(
                        new VertexAiProvider.Settings(" ", "global", null, null, null), RestClient.create(), null, null))
                .withMessage("Anthropic on Vertex AI needs a Google Cloud project");
        assertThatIllegalArgumentException().isThrownBy(() -> new VertexAnthropicProvider(
                        new VertexAiProvider.Settings("p", "evil.example/x", null, null, null), RestClient.create(), null, null))
                .withMessageContaining("is not a Google Cloud location");
    }

    // ---- chat --------------------------------------------------------------------------------------------------

    @Test
    void chatGoesToRawPredict_withABearerToken_theModelInThePath_andTheVersionInTheBody() {
        expectToken("ya29.claude");
        vertex.expect(requestTo(MODELS + MODEL + ":rawPredict"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer ya29.claude"))
                .andExpect(headerDoesNotExist("anthropic-version"))
                .andExpect(headerDoesNotExist("x-api-key"))
                .andExpect(jsonPath("$.anthropic_version").value("vertex-2023-10-16"))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andExpect(jsonPath("$.messages[0].role").value("user"))
                .andExpect(jsonPath("$.system").value("Be brief."))
                .andExpect(jsonPath("$.temperature").value(0.3))
                .andExpect(jsonPath("$.tools[0].name").value("get_weather"))
                .andRespond(withSuccess(answer("Hello", "end_turn"), MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(ChatRequest.builder().model("vertex-anthropic/" + MODEL)
                .messages(List.of(MultimodalMessage.builder().role("system")
                        .content(List.of(new ContentBlock.TextBlock("Be brief."))).build(), MultimodalMessage.user("Hi")))
                .temperature(0.3)
                .tools(List.of(ToolDefinition.builder().name("get_weather").parameters(Map.of("type", "object")).build()))
                .build());

        vertex.verify();
        assertThat(response.getModel()).isEqualTo("vertex-anthropic/" + MODEL);
        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("Hello");
        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("stop");
        assertThat(response.getUsage().getPromptTokens()).isEqualTo(5);
        assertThat(response.getGatewayHeaders()).as("Vertex AI takes the sampling parameters").isNullOrEmpty();
    }

    @Test
    void aRouteThatNamesTheProviderMaySendTheBareName() {
        expectToken("ya29.bare");
        vertex.expect(requestTo(MODELS + MODEL + ":rawPredict"))
                .andRespond(withSuccess(answer("ok", "end_turn"), MediaType.APPLICATION_JSON));
        provider.chat(request(MODEL));
        vertex.verify();
    }

    @Test
    void aToolCallComesBackAsOne() {
        expectToken("ya29.tool");
        vertex.expect(requestTo(MODELS + MODEL + ":rawPredict"))
                .andRespond(withSuccess("""
                        {"id": "msg_1", "type": "message", "role": "assistant",
                         "content": [{"type": "tool_use", "id": "toolu_1", "name": "get_weather", "input": {"city": "Paris"}}],
                         "stop_reason": "tool_use", "usage": {"input_tokens": 9, "output_tokens": 4}}
                        """, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(ChatRequest.builder().model("vertex-anthropic/" + MODEL)
                .messages(List.of(MultimodalMessage.user("Weather in Paris?")))
                .tools(List.of(ToolDefinition.builder().name("get_weather").parameters(Map.of("type", "object")).build()))
                .build());

        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("tool_calls");
        assertThat(response.getChoices().get(0).getMessage().getToolCalls()).singleElement()
                .satisfies(call -> assertThat(call.getName()).isEqualTo("get_weather"));
    }

    @Test
    void aModelNameThatIsNotOneIsRefused_soItCannotNameAnotherPath() {
        assertThatThrownBy(() -> provider.chat(request("vertex-anthropic/../../other:rawPredict")))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.getCode()).isEqualTo("INVALID_REQUEST"))
                .hasMessageContaining("is not a model name Vertex AI serves");
    }

    // ---- streaming ---------------------------------------------------------------------------------------------

    @Test
    void aStreamGoesToStreamRawPredict_andIsReadAsAnthropicsStream() {
        expectToken("ya29.stream");
        vertex.expect(requestTo(MODELS + MODEL + ":streamRawPredict"))
                .andExpect(header("Authorization", "Bearer ya29.stream"))
                .andExpect(jsonPath("$.anthropic_version").value("vertex-2023-10-16"))
                .andExpect(jsonPath("$.stream").value(true))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andRespond(withSuccess(TOOL_STREAM, MediaType.TEXT_EVENT_STREAM));

        List<SseChunk> chunks = drain(provider.streamChat(ChatRequest.builder().model("vertex-anthropic/" + MODEL)
                .messages(List.of(MultimodalMessage.user("Weather in Paris?"))).stream(true)
                .tools(List.of(ToolDefinition.builder().name("get_weather").parameters(Map.of("type", "object")).build()))
                .build()));

        vertex.verify();
        assertThat(chunks.get(0).getDelta()).isEqualTo("I'll check.");
        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk.getToolCalls()).isNotEmpty());
        SseChunk last = chunks.get(chunks.size() - 1);
        assertThat(last.getFinishReason()).isEqualTo("tool_calls");
        assertThat(last.isDone()).isTrue();
    }

    @Test
    void aRefusedStreamKeepsVertexsReason() {
        expectToken("ya29.busy");
        vertex.expect(requestTo(MODELS + MODEL + ":streamRawPredict"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":429,\"message\":\"Quota exceeded.\",\"status\":\"RESOURCE_EXHAUSTED\"}}"));

        assertThatThrownBy(() -> provider.streamChat(ChatRequest.builder().model("vertex-anthropic/" + MODEL)
                .messages(List.of(MultimodalMessage.user("Hi"))).stream(true).build()))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.getUpstreamStatus()).isEqualTo(429))
                .hasMessageStartingWith("Anthropic on Vertex AI streaming error 429");
    }

    // ---- the Messages API sent on as it came -------------------------------------------------------------------

    @Test
    void aMessagesBodyIsSentOnAsItCame_lessItsModel_withVertexsVersion() {
        expectToken("ya29.pass");
        vertex.expect(requestTo(MODELS + MODEL + ":rawPredict"))
                .andExpect(headerDoesNotExist("anthropic-version"))
                .andExpect(header("anthropic-beta", "interleaved-thinking-2025-05-14"))
                .andExpect(jsonPath("$.anthropic_version").value("vertex-2023-10-16"))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andExpect(jsonPath("$.thinking.budget_tokens").value(1024))
                .andExpect(jsonPath("$.max_tokens").value(2048))
                .andRespond(withSuccess(answer("hi", "end_turn"), MediaType.APPLICATION_JSON));

        String json = "{\"model\":\"vertex-anthropic/" + MODEL + "\",\"max_tokens\":2048,"
                + "\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":1024},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}";
        AnthropicMessagesBody body = AnthropicMessagesBody.parse(json.getBytes(StandardCharsets.UTF_8));
        ChatResponse response = provider.chat(ChatRequest.builder().model("vertex-anthropic/" + MODEL)
                .messages(body.messages())
                .anthropic(new AnthropicPassthrough(null, Map.of(), "interleaved-thinking-2025-05-14", body, "2023-06-01"))
                .build());

        vertex.verify();
        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("hi");
    }

    @Test
    void aStreamedMessagesBodyGoesToStreamRawPredict() {
        expectToken("ya29.passstream");
        vertex.expect(requestTo(MODELS + MODEL + ":streamRawPredict"))
                .andExpect(jsonPath("$.anthropic_version").value("vertex-2023-10-16"))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andExpect(jsonPath("$.stream").value(true))
                .andRespond(withSuccess(TOOL_STREAM, MediaType.TEXT_EVENT_STREAM));

        String json = "{\"model\":\"" + MODEL + "\",\"max_tokens\":64,\"stream\":true,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}";
        AnthropicMessagesBody body = AnthropicMessagesBody.parse(json.getBytes(StandardCharsets.UTF_8));
        List<SseChunk> chunks = drain(provider.streamChat(ChatRequest.builder().model("vertex-anthropic/" + MODEL)
                .messages(body.messages()).stream(true)
                .anthropic(new AnthropicPassthrough(null, Map.of(), null, body, "2023-06-01"))
                .build()));

        vertex.verify();
        assertThat(chunks).isNotEmpty();
    }

    // ---- the credential ----------------------------------------------------------------------------------------

    @Test
    void itReadsItsOwnSecret_notGeminiOnVertexs() {
        SecretProvider onlyGemini = key -> VertexAiCredentials.SECRET.equals(key)
                ? Optional.of("{\"type\":\"nonsense\"}") : Optional.empty();
        SecretProvider own = key -> VertexAnthropicProvider.SECRET.equals(key)
                ? Optional.of(KEYS.serviceAccountJson()) : Optional.empty();
        assertThat(new VertexAiCredentials(own, null, VertexAnthropicProvider.SECRET).resolve(null).cacheKey())
                .startsWith("json:");
        assertThat(new VertexAiCredentials(onlyGemini, "/no/such/file.json", VertexAnthropicProvider.SECRET)
                .resolve(null).cacheKey()).as("vertex-ai's secret is not read").startsWith("file:");
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    private static final String TOOL_STREAM = """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_9","usage":{"input_tokens":12,"output_tokens":1}}}

            event: content_block_start
            data: {"index":0,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"index":0,"delta":{"type":"text_delta","text":"I'll check."}}

            event: content_block_stop
            data: {"index":0}

            event: content_block_start
            data: {"index":1,"content_block":{"type":"tool_use","id":"toolu_01","name":"get_weather","input":{}}}

            event: content_block_delta
            data: {"index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"city\\": \\"Paris\\"}"}}

            event: content_block_stop
            data: {"index":1}

            event: message_delta
            data: {"delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":20}}

            event: message_stop
            data: {}

            """;

    private void expectToken(String value) {
        google.expect(ExpectedCount.once(), requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"" + value + "\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));
    }

    private static ChatRequest request(String model) {
        return ChatRequest.builder().model(model).messages(List.of(MultimodalMessage.user("Hi"))).build();
    }

    private static String answer(String text, String stop) {
        return """
                {"id": "msg_1", "type": "message", "role": "assistant",
                 "content": [{"type": "text", "text": "%s"}],
                 "stop_reason": "%s", "usage": {"input_tokens": 5, "output_tokens": 2}}
                """.formatted(text, stop);
    }

    private static List<SseChunk> drain(Iterator<SseChunk> iterator) {
        List<SseChunk> out = new ArrayList<>();
        iterator.forEachRemaining(out::add);
        return out;
    }
}
