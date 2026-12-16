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
package com.dvarahq.providers.bedrock;

import com.dvarahq.core.model.AnthropicMessagesBody;
import com.dvarahq.core.model.AnthropicPassthrough;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ToolDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** A Messages API caller's cache_control markers become Converse cachePoints at the same places. */
class BedrockCallerCacheMarkerTest {

    private static final String OK = """
            {"output":{"message":{"role":"assistant","content":[{"text":"hi"}]}},"stopReason":"end_turn",
             "usage":{"inputTokens":1,"outputTokens":1,"totalTokens":2}}""";

    private static final String CACHING_MODEL = "bedrock/us.anthropic.claude-sonnet-4-5-20250929-v1:0";

    /** Markers on a tool, the system prompt, a user block and a tool result: four places. */
    private static final String FOUR_MARKERS = """
            {"model": "m", "max_tokens": 100,
             "tools": [{"name": "read_file", "input_schema": {"type": "object"}},
                       {"name": "grep", "input_schema": {"type": "object"}, "cache_control": {"type": "ephemeral"}},
                       {"name": "edit", "input_schema": {"type": "object"}}],
             "system": [{"type": "text", "text": "You are careful.", "cache_control": {"type": "ephemeral"}}],
             "messages": [
               {"role": "user", "content": [{"type": "text", "text": "Fix it", "cache_control": {"type": "ephemeral"}},
                                            {"type": "text", "text": "Please"}]},
               {"role": "assistant", "content": [
                 {"type": "tool_use", "id": "t1", "name": "read_file", "input": {"path": "a"}}]},
               {"role": "user", "content": [
                 {"type": "tool_result", "tool_use_id": "t1", "content": "line one",
                  "cache_control": {"type": "ephemeral"}}]}]}
            """;

    private MockRestServiceServer server;
    private BedrockProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://bedrock-runtime.us-east-1.amazonaws.com");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new BedrockProvider(builder.build());
    }

    private static ChatRequest request(String model, String json) {
        AnthropicMessagesBody body = AnthropicMessagesBody.parse(json.getBytes(StandardCharsets.UTF_8));
        List<ToolDefinition> tools = new java.util.ArrayList<>();
        body.raw().path("tools").forEach(t -> tools.add(ToolDefinition.builder().name(t.path("name").asText())
                .parameters(Map.of("type", "object")).build()));
        return ChatRequest.builder().model(model).messages(body.messages()).maxTokens(100)
                .tools(tools.isEmpty() ? null : tools)
                .anthropic(new AnthropicPassthrough(null, null, null, body)).build();
    }

    private org.springframework.test.web.client.ResponseActions expectConverse() {
        return server.expect(requestTo(containsString("/converse"))).andExpect(method(HttpMethod.POST));
    }

    @Test
    void eachMarkerBecomesACachePointRightAfterTheMarkedBlock_textAndOrderKept() {
        provider.setPromptCacheMarker(true);   // the caller's markers replace the provider's own
        expectConverse()
                .andExpect(jsonPath("$.toolConfig.tools.length()").value(4))
                .andExpect(jsonPath("$.toolConfig.tools[0].toolSpec.name").value("read_file"))
                .andExpect(jsonPath("$.toolConfig.tools[1].toolSpec.name").value("grep"))
                .andExpect(jsonPath("$.toolConfig.tools[2].cachePoint.type").value("default"))
                .andExpect(jsonPath("$.toolConfig.tools[3].toolSpec.name").value("edit"))
                .andExpect(jsonPath("$.system.length()").value(2))
                .andExpect(jsonPath("$.system[0].text").value("You are careful."))
                .andExpect(jsonPath("$.system[1].cachePoint.type").value("default"))
                .andExpect(jsonPath("$.messages[0].content.length()").value(3))
                .andExpect(jsonPath("$.messages[0].content[0].text").value("Fix it"))
                .andExpect(jsonPath("$.messages[0].content[1].cachePoint.type").value("default"))
                .andExpect(jsonPath("$.messages[0].content[2].text").value("Please"))
                .andExpect(jsonPath("$.messages[1].content.length()").value(1))
                .andExpect(jsonPath("$.messages[2].content[0].toolResult.toolUseId").value("t1"))
                .andExpect(jsonPath("$.messages[2].content[1].cachePoint.type").value("default"))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));

        ChatRequest request = request(CACHING_MODEL, FOUR_MARKERS);
        assertThat(provider.takesCacheMarkers(request)).isEqualTo(4);
        provider.chat(request);

        server.verify();
    }

    @Test
    void moreMarkersThanBedrockTakes_theLastFourAreKept() {
        String five = FOUR_MARKERS.replace("{\"type\": \"text\", \"text\": \"Please\"}",
                "{\"type\": \"text\", \"text\": \"Please\", \"cache_control\": {\"type\": \"ephemeral\"}}");
        expectConverse()
                .andExpect(jsonPath("$.toolConfig.tools.length()").value(3))       // the first, on a tool, left out
                .andExpect(jsonPath("$.system[1].cachePoint.type").value("default"))
                .andExpect(jsonPath("$.messages[0].content[1].cachePoint.type").value("default"))
                .andExpect(jsonPath("$.messages[0].content[3].cachePoint.type").value("default"))
                .andExpect(jsonPath("$.messages[2].content[1].cachePoint.type").value("default"))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));

        ChatRequest request = request(CACHING_MODEL, five);
        assertThat(request.cacheMarkers()).hasSize(5);
        assertThat(provider.takesCacheMarkers(request)).isEqualTo(4);
        provider.chat(request);

        server.verify();
    }

    @Test
    void noCallerMarkers_theProviderMarkerStaysAsBefore() {
        provider.setPromptCacheMarker(true);
        String none = FOUR_MARKERS.replaceAll(",\\s*\"cache_control\": \\{\"type\": \"ephemeral\"}", "");
        expectConverse()
                .andExpect(jsonPath("$.system[1].cachePoint.type").value("default"))
                .andExpect(jsonPath("$.toolConfig.tools.length()").value(3))
                .andExpect(jsonPath("$.messages[0].content.length()").value(2))
                .andExpect(jsonPath("$.messages[2].content.length()").value(1))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));

        ChatRequest request = request(CACHING_MODEL, none);
        assertThat(request.cacheMarkers()).isEmpty();
        assertThat(provider.takesCacheMarkers(request)).isZero();
        provider.chat(request);

        server.verify();
    }

    @Test
    void aModelWithoutPromptCaching_takesNoMarker() {
        expectConverse()
                .andExpect(jsonPath("$..cachePoint").doesNotExist())
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));

        ChatRequest request = request("bedrock/anthropic.claude-3-haiku-20240307-v1:0", FOUR_MARKERS);
        assertThat(provider.takesCacheMarkers(request)).isZero();
        provider.chat(request);

        server.verify();
    }

    @Test
    void whichModelsCachePrompts() {
        assertThat(BedrockProvider.cachesPrompts("anthropic.claude-sonnet-4-5-20250929-v1:0")).isTrue();
        assertThat(BedrockProvider.cachesPrompts("global.anthropic.claude-opus-4-6-v1")).isTrue();
        assertThat(BedrockProvider.cachesPrompts("anthropic.claude-3-5-haiku-20241022-v1:0")).isTrue();
        assertThat(BedrockProvider.cachesPrompts(
                "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-haiku-4-5-20251001-v1:0"))
                .isTrue();
        assertThat(BedrockProvider.cachesPrompts("anthropic.claude-3-5-sonnet-20241022-v2:0")).isFalse();
        assertThat(BedrockProvider.cachesPrompts("anthropic.claude-3-haiku-20240307-v1:0")).isFalse();
        assertThat(BedrockProvider.cachesPrompts("meta.llama3-70b-instruct-v1:0")).isFalse();
        assertThat(BedrockProvider.cachesPrompts(null)).isFalse();
    }
}
