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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Each preset against a stub of its host: a chat, a stream and a tool call, sent to the preset's address with the
 * instance's key. A live run against the real hosts is {@code CompatiblePresetLiveSmokeTest}, which needs real keys
 * and runs only when they are given.
 */
class CompatiblePresetStubSmokeTest {

    /** The address used for the self-hosted preset, which has none of its own. */
    private static final String SELF_HOSTED = "http://vllm.test:8000/v1";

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

    @ParameterizedTest
    @EnumSource(CompatiblePreset.class)
    void chat(CompatiblePreset preset) {
        Stub stub = stub(preset);
        stub.server.expect(requestTo(stub.baseUrl + "/chat/completions"))
                .andExpect(header("Authorization", "Bearer key-" + preset.id()))
                .andExpect(jsonPath("$.model").value("m"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        ChatResponse response = stub.provider.chat(request().build());

        stub.server.verify();
        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("hi");
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(4);
    }

    @ParameterizedTest
    @EnumSource(CompatiblePreset.class)
    void stream(CompatiblePreset preset) {
        Stub stub = stub(preset);
        stub.server.expect(requestTo(stub.baseUrl + "/chat/completions"))
                .andExpect(header("Authorization", "Bearer key-" + preset.id()))
                .andExpect(jsonPath("$.stream").value(true))
                .andExpect(jsonPath("$.stream_options.include_usage").value(true))
                .andRespond(withSuccess(STREAM, MediaType.TEXT_EVENT_STREAM));

        List<SseChunk> chunks = drain(stub.provider.streamChat(request().stream(true).build()));

        stub.server.verify();
        assertThat(chunks).extracting(SseChunk::getDelta).contains("Hel", "lo");
        assertThat(chunks).anySatisfy(c -> assertThat(c.getUsage()).isNotNull()
                .satisfies(u -> assertThat(u.getTotalTokens()).isEqualTo(5)));
    }

    @ParameterizedTest
    @EnumSource(CompatiblePreset.class)
    void toolCall(CompatiblePreset preset) {
        Stub stub = stub(preset);
        stub.server.expect(requestTo(stub.baseUrl + "/chat/completions"))
                .andExpect(jsonPath("$.tools[0].function.name").value("get_weather"))
                .andRespond(withSuccess(TOOL_ANSWER, MediaType.APPLICATION_JSON));

        ChatResponse response = stub.provider.chat(request()
                .tools(List.of(ToolDefinition.builder().name("get_weather").description("Get weather")
                        .parameters(Map.of("type", "object")).build()))
                .build());

        stub.server.verify();
        var calls = response.getChoices().get(0).getMessage().getToolCalls();
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).getName()).isEqualTo("get_weather");
        assertThat(calls.get(0).getArguments()).contains("Paris");
        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("tool_calls");
    }

    /** A host that refuses a field: it is removed from the chat body, and the rest is sent as before. */
    @Test
    void droppedFieldsAreNotSent() {
        Stub stub = stub(CompatiblePreset.TOGETHER, List.of("seed", "user"));
        stub.server.expect(requestTo(stub.baseUrl + "/chat/completions"))
                .andExpect(jsonPath("$.seed").doesNotExist())
                .andExpect(jsonPath("$.user").doesNotExist())
                .andExpect(jsonPath("$.temperature").value(0.5))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        stub.provider.chat(request().seed(7L).user("u1").temperature(0.5).build());

        stub.server.verify();
    }

    /** Dropping stream_options stops a stream asking for usage; the stream itself still runs. */
    @Test
    void droppingStreamOptionsStopsAskingForUsage() {
        Stub stub = stub(CompatiblePreset.VLLM, List.of("stream_options"));
        stub.server.expect(requestTo(stub.baseUrl + "/chat/completions"))
                .andExpect(jsonPath("$.stream").value(true))
                .andExpect(jsonPath("$.stream_options").doesNotExist())
                .andRespond(withSuccess(STREAM, MediaType.TEXT_EVENT_STREAM));

        assertThat(drain(stub.provider.streamChat(request().stream(true).build())))
                .extracting(SseChunk::getDelta).contains("Hel", "lo");
        stub.server.verify();
    }

    @Test
    void theFieldsEveryRequestNeedsCannotBeDropped() {
        for (String field : List.of("messages", "model", "stream")) {
            assertThatThrownBy(() -> new OpenAiCompatibleInstanceProvider("x", List.of("m"), List.of(field),
                    RestClient.create("https://a/v1")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("'" + field + "' cannot be dropped");
        }
    }

    private static ChatRequest.ChatRequestBuilder request() {
        return ChatRequest.builder().model("m").messages(List.of(MultimodalMessage.user("hi")));
    }

    private static List<SseChunk> drain(Iterator<SseChunk> it) {
        List<SseChunk> out = new ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }

    private static Stub stub(CompatiblePreset preset) {
        return stub(preset, List.of());
    }

    private static Stub stub(CompatiblePreset preset, List<String> dropFields) {
        String baseUrl = preset.defaultBaseUrl().orElse(SELF_HOSTED);
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = key -> Optional.of("key-" + preset.id())
                .filter(k -> key.equals("provider." + preset.id() + ".api-key"));
        var provider = new OpenAiCompatibleInstanceProvider(preset.id(), List.of("m"), dropFields, secrets, baseUrl,
                builder);
        return new Stub(baseUrl, server, provider);
    }

    private record Stub(String baseUrl, MockRestServiceServer server, OpenAiCompatibleInstanceProvider provider) {
    }
}
