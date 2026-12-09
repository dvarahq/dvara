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
package com.dvarahq.providers.anthropic;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.provider.ProviderCapabilities;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest;

class AnthropicProviderTest {

    private MockRestServiceServer server;
    private AnthropicProvider     provider;
    /** The same mock server, spoken to on 2023-06-01, where the sampling parameters still go upstream. */
    private AnthropicProvider     provider20230601;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder()
                .baseUrl("https://api.anthropic.com");
        server   = MockRestServiceServer.bindTo(builder).build();
        provider = new AnthropicProvider(builder.build());
        provider20230601 = new AnthropicProvider(builder.build(), "2023-06-01");
    }

    // -------------------------------------------------------------------------
    // Routing / capability
    // -------------------------------------------------------------------------

    @Test
    void supports_claudePrefixModel_returnsTrue() {
        ChatRequest request = ChatRequest.builder().model("claude-sonnet-4-5").messages(List.of()).build();
        assertThat(provider.supports(request)).isTrue();
    }

    @Test
    void supports_gptModel_returnsFalse() {
        ChatRequest request = ChatRequest.builder().model("gpt-4o").messages(List.of()).build();
        assertThat(provider.supports(request)).isFalse();
    }

    @Test
    void supportsEmbedding_alwaysReturnsFalse() {
        assertThat(provider.supportsEmbedding("any-model")).isFalse();
    }

    @Test
    void name_returnsAnthropic() {
        assertThat(provider.name()).isEqualTo("anthropic");
    }

    // -------------------------------------------------------------------------
    // chat() — happy path
    // -------------------------------------------------------------------------

    @Test
    void chat_stop_travelsAsStopSequences() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.content().string(org.hamcrest.Matchers.containsString("\"stop_sequences\":[\"END\"]")))
              .andRespond(withSuccess(anthropicSuccessBody("msg-1", "end_turn", "hi", 1, 1), MediaType.APPLICATION_JSON));

        provider.chat(ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.user("Hi")))
                .stop(List.of("END"))
                .build());
        server.verify();
    }

    /**
     * Anthropic's current models refuse temperature and top_p together, and a translated request (Gemini CLI
     * always sends temperature 1, topP 0.95) carries both: temperature goes, top_p is left out.
     */
    @Test
    void chat_temperatureAndTopPTogether_sendsOnlyTemperature() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(jsonPath("$.temperature").value(1.0))
              .andExpect(jsonPath("$.top_p").doesNotExist())
              .andRespond(withSuccess(anthropicSuccessBody("msg-1", "end_turn", "hi", 1, 1), MediaType.APPLICATION_JSON));

        provider20230601.chat(ChatRequest.builder().model("claude-haiku-4-5")
                .messages(List.of(MultimodalMessage.user("Hi"))).temperature(1.0).topP(0.95).build());
        server.verify();
    }

    @Test
    void chat_topPAlone_isSent() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(jsonPath("$.top_p").value(0.95))
              .andExpect(jsonPath("$.temperature").doesNotExist())
              .andRespond(withSuccess(anthropicSuccessBody("msg-1", "end_turn", "hi", 1, 1), MediaType.APPLICATION_JSON));

        provider20230601.chat(ChatRequest.builder().model("claude-haiku-4-5")
                .messages(List.of(MultimodalMessage.user("Hi"))).topP(0.95).build());
        server.verify();
    }

    // -------------------------------------------------------------------------
    // API version 2026-10-21 (the default since 1.12.0)
    // -------------------------------------------------------------------------

    /**
     * 2026-10-21 refuses temperature, top_p and top_k even at their defaults, so a translation leaves them out and the
     * response names what was not applied.
     */
    @Test
    void chat_on20261021_leavesSamplingParametersOutAndSaysSo() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(header("anthropic-version", "2026-10-21"))
              .andExpect(jsonPath("$.temperature").doesNotExist())
              .andExpect(jsonPath("$.top_p").doesNotExist())
              .andRespond(withSuccess(anthropicSuccessBody("msg-1", "end_turn", "hi", 1, 1), MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(ChatRequest.builder().model("claude-haiku-4-5")
                .messages(List.of(MultimodalMessage.user("Hi"))).temperature(0.2).topP(0.9).build());
        assertThat(response.getGatewayHeaders()).containsEntry("X-Gateway-Params-Not-Applied", "temperature, top_p");
        server.verify();
    }

    @Test
    void chat_on20261021_withNoSamplingParameters_addsNoHeader() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(header("anthropic-version", "2026-10-21"))
              .andRespond(withSuccess(anthropicSuccessBody("msg-1", "end_turn", "hi", 1, 1), MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(ChatRequest.builder().model("claude-haiku-4-5")
                .messages(List.of(MultimodalMessage.user("Hi"))).build());
        assertThat(response.getGatewayHeaders()).isNullOrEmpty();
        server.verify();
    }

    /** A Messages API caller's own body goes with the caller's own version, whatever the provider's setting. */
    @Test
    void chat_aCallersOwnBodyGoesWithTheCallersVersion() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(header("anthropic-version", "2023-06-01"))
              .andExpect(jsonPath("$.temperature").value(0.2))
              .andRespond(withSuccess(anthropicSuccessBody("msg-1", "end_turn", "hi", 1, 1), MediaType.APPLICATION_JSON));

        String json = "{\"model\":\"claude-haiku-4-5\",\"max_tokens\":10,\"temperature\":0.2,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}";
        com.dvarahq.core.model.AnthropicMessagesBody body = com.dvarahq.core.model.AnthropicMessagesBody.parse(
                json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ChatResponse response = provider.chat(ChatRequest.builder().model("claude-haiku-4-5")
                .messages(body.messages()).temperature(0.2)
                .anthropic(new com.dvarahq.core.model.AnthropicPassthrough(null, Map.of(), null, body, "2023-06-01"))
                .build());
        assertThat(response.getGatewayHeaders()).as("nothing was left out of the caller's own body").isNullOrEmpty();
        server.verify();
    }

    @Test
    void anUnknownApiVersionIsRefusedAtStart() {
        assertThatThrownBy(() -> new AnthropicProvider(RestClient.builder().build(), "2099-01-01"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2026-10-21 or 2023-06-01");
    }

    /** A refused stream keeps Anthropic's reason, so the caller learns what to change. */
    @Test
    void streamChat_aRefusalKeepsAnthropicsReason() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                      .withBadRequest().contentType(MediaType.APPLICATION_JSON).body("""
                      {"type":"error","error":{"type":"invalid_request_error","message":"`temperature` and `top_p` cannot both be specified for this model. Please use only one."}}
                      """));

        assertThatThrownBy(() -> provider.streamChat(ChatRequest.builder().model("claude-haiku-4-5")
                .messages(List.of(MultimodalMessage.user("Hi"))).stream(true).build()))
                .hasMessageContaining("Anthropic streaming error 400")
                .hasMessageContaining("cannot both be specified");
    }

    @Test
    void chat_seed_isRefusedNotDropped() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> provider.chat(ChatRequest.builder()
                        .model("claude-sonnet-4-5")
                        .messages(List.of(MultimodalMessage.user("Hi")))
                        .seed(42L)
                        .build()))
                .isInstanceOf(com.dvarahq.core.exception.GatewayException.class)
                .hasMessageContaining("seed is not supported by Anthropic")
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(
                        ((com.dvarahq.core.exception.GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"));
    }

    @Test
    void chat_successResponse_returnsMappedChatResponse() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andRespond(withSuccess(anthropicSuccessBody("msg-123", "end_turn", "Paris", 10, 3), MediaType.APPLICATION_JSON));

        ChatRequest request = ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.user("Capital of France?")))
                .build();

        ChatResponse response = provider.chat(request);

        assertThat(response.getId()).isEqualTo("msg-123");
        assertThat(response.getModel()).isEqualTo("claude-sonnet-4-5");
        assertThat(response.getChoices()).hasSize(1);
        assertThat(response.getChoices().get(0).getMessage().getRole()).isEqualTo("assistant");
        assertThat(response.getUsage().getPromptTokens()).isEqualTo(10);
        assertThat(response.getUsage().getCompletionTokens()).isEqualTo(3);
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(13);

        server.verify();
    }

    @Test
    void chat_endTurnStopReason_isMappedToStop() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andRespond(withSuccess(anthropicSuccessBody("msg-1", "end_turn", "ok", 5, 2), MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(chatRequest("claude-sonnet-4-5", "Hello"));

        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("stop");

        server.verify();
    }

    @Test
    void chat_maxTokensStopReason_isPassedThrough() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andRespond(withSuccess(anthropicSuccessBody("msg-2", "max_tokens", "truncated...", 5, 100), MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(chatRequest("claude-sonnet-4-5", "Write a novel"));

        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("max_tokens");

        server.verify();
    }

    @Test
    void chat_usageTokensAreMappedCorrectly() {
        // input_tokens maps to promptTokens and output_tokens to completionTokens.
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andRespond(withSuccess(anthropicSuccessBody("msg-3", "end_turn", "hi", 42, 7), MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(chatRequest("claude-sonnet-4-5", "Hi"));

        assertThat(response.getUsage().getPromptTokens()).isEqualTo(42);
        assertThat(response.getUsage().getCompletionTokens()).isEqualTo(7);
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(49);

        server.verify();
    }

    @Test
    void chat_systemMessageIsExtractedFromMessages() {
        // System messages are sent in the separate "system" field, not in the "messages" array.
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andRespond(withSuccess(anthropicSuccessBody("msg-4", "end_turn", "Sure!", 15, 4), MediaType.APPLICATION_JSON));

        ChatRequest request = ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(
                        MultimodalMessage.builder()
                                .role("system")
                                .content(List.of(new com.dvarahq.core.model.ContentBlock.TextBlock("You are helpful.")))
                                .build(),
                        MultimodalMessage.user("Can you help?")
                ))
                .build();

        ChatResponse response = provider.chat(request);

        assertThat(response.getId()).isEqualTo("msg-4");

        server.verify();
    }

    /**
     * Anthropic takes one system prompt, so every system message goes into it, in the order sent, with a blank
     * line between them. Keeping only one would drop the caller's other instructions without a word.
     */
    @Test
    void chat_twoSystemMessages_bothReachTheSystemPromptInOrder() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(jsonPath("$.system").value("Answer in French.\n\nBe brief."))
              .andExpect(jsonPath("$.messages.length()").value(1))
              .andExpect(jsonPath("$.messages[0].role").value("user"))
              .andRespond(withSuccess(anthropicSuccessBody("msg-5", "end_turn", "Oui.", 12, 2), MediaType.APPLICATION_JSON));

        provider.chat(ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(
                        MultimodalMessage.builder().role("system")
                                .content(List.of(new ContentBlock.TextBlock("Answer in French."))).build(),
                        MultimodalMessage.builder().role("system")
                                .content(List.of(new ContentBlock.TextBlock("Be brief."))).build(),
                        MultimodalMessage.user("Can you help?")))
                .build());

        server.verify();
    }

    // -------------------------------------------------------------------------
    // chat() — errors
    // -------------------------------------------------------------------------

    @Test
    void chat_serverError_throwsGatewayException() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andRespond(withServerError());

        assertThatThrownBy(() -> provider.chat(chatRequest("claude-sonnet-4-5", "Hello")))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("Anthropic API error")
                .satisfies(ex -> assertThat(((GatewayException) ex).getCode()).isEqualTo("PROVIDER_ERROR"));

        server.verify();
    }

    @Test
    void chat_unauthorizedError_throwsGatewayException() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andRespond(withUnauthorizedRequest());

        assertThatThrownBy(() -> provider.chat(chatRequest("claude-sonnet-4-5", "Hello")))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("401")
                .hasMessageContaining("invalid API key")
                .satisfies(ex -> assertThat(((GatewayException) ex).getCode()).isEqualTo("PROVIDER_ERROR"));

        server.verify();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static ChatRequest chatRequest(String model, String userText) {
        return ChatRequest.builder()
                .model(model)
                .messages(List.of(MultimodalMessage.user(userText)))
                .build();
    }

    private static String anthropicSuccessBody(String id, String stopReason,
                                               String text, int inputTokens, int outputTokens) {
        return """
                {
                  "id": "%s",
                  "type": "message",
                  "role": "assistant",
                  "content": [{"type": "text", "text": "%s"}],
                  "model": "claude-sonnet-4-5",
                  "stop_reason": "%s",
                  "usage": {"input_tokens": %d, "output_tokens": %d}
                }
                """.formatted(id, text, stopReason, inputTokens, outputTokens);
    }

    // -------------------------------------------------------------------------
    // capabilities()
    // -------------------------------------------------------------------------

    @Test
    void capabilities_returnsExpectedValues() {
        ProviderCapabilities caps = provider.capabilities();

        assertThat(caps.supportsStreaming()).isTrue();
        assertThat(caps.supportsVision()).isTrue();
        assertThat(caps.supportsToolCalls()).isTrue();
        assertThat(caps.supportsStreamingToolCalls()).isTrue();
        assertThat(caps.supportsStructuredOutputs()).isTrue();
        assertThat(caps.supportsJsonMode()).isTrue();
        assertThat(caps.maxContextTokens()).isEqualTo(200_000);
    }

    // -------------------------------------------------------------------------
    // response_format
    // -------------------------------------------------------------------------

    @Test
    void chat_jsonObjectFormat_appendsSystemPrompt() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andExpect(content().string(containsString("Respond with valid JSON")))
              .andRespond(withSuccess(anthropicSuccessBody("msg-jo", "end_turn", "valid json output", 10, 5),
                      MediaType.APPLICATION_JSON));

        ChatRequest request = ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.user("Return JSON")))
                .responseFormat(new ResponseFormat.JsonObject())
                .build();

        ChatResponse response = provider.chat(request);
        assertThat(response.getId()).isEqualTo("msg-jo");

        server.verify();
    }

    @Test
    void chat_jsonSchemaFormat_rewritesToToolUse() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andExpect(content().string(containsString("structured_output")))
              .andExpect(content().string(containsString("tools")))
              .andRespond(withSuccess("""
                      {
                        "id": "msg-js", "type": "message", "role": "assistant",
                        "content": [{"type": "tool_use", "id": "tu_1", "name": "structured_output", "input": {"name": "John"}}],
                        "model": "claude-sonnet-4-5", "stop_reason": "tool_use",
                        "usage": {"input_tokens": 10, "output_tokens": 5}
                      }
                      """, MediaType.APPLICATION_JSON));

        ChatRequest request = ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.user("Return structured")))
                .responseFormat(new ResponseFormat.JsonSchema("test", Map.of("type", "object"), false))
                .build();

        ChatResponse response = provider.chat(request);
        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("stop");
        String text = response.getChoices().get(0).getMessage().getContent().get(0).toString();
        assertThat(text).contains("name");
        assertThat(text).contains("John");

        server.verify();
    }

    @Test
    void chat_jsonSchemaStrict_setsDowngradeHeader() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andRespond(withSuccess("""
                      {
                        "id": "msg-strict", "type": "message", "role": "assistant",
                        "content": [{"type": "tool_use", "id": "tu_2", "name": "structured_output", "input": {"key": "val"}}],
                        "model": "claude-sonnet-4-5", "stop_reason": "tool_use",
                        "usage": {"input_tokens": 10, "output_tokens": 5}
                      }
                      """, MediaType.APPLICATION_JSON));

        ChatRequest request = ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.user("Return structured")))
                .responseFormat(new ResponseFormat.JsonSchema("test", Map.of("type", "object"), true))
                .build();

        ChatResponse response = provider.chat(request);
        assertThat(response.getGatewayHeaders()).containsEntry("X-Gateway-Strict-Downgraded", "true");

        server.verify();
    }

    @Test
    void chat_aFailedToolResult_isSentWithIsError() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andExpect(jsonPath("$.messages[1].content[0].type").value("tool_result"))
              .andExpect(jsonPath("$.messages[1].content[0].is_error").value(true))
              .andExpect(jsonPath("$.messages[2].content[0].is_error").doesNotExist())
              .andRespond(withSuccess(anthropicSuccessBody("msg-err", "end_turn", "ok", 5, 1),
                      MediaType.APPLICATION_JSON));

        MultimodalMessage failed = MultimodalMessage.toolResult("toolu_1", "no such file");
        failed.setToolError(true);
        ChatRequest request = ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(
                        MultimodalMessage.user("Read a.txt and b.txt"),
                        failed,
                        MultimodalMessage.toolResult("toolu_2", "hello")))
                .build();

        provider.chat(request);
        server.verify();
    }

    // -------------------------------------------------------------------------
    // Multimodal (vision)
    // -------------------------------------------------------------------------

    @Test
    void chat_imageBlockInUserMessage_isForwardedAsNativeAnthropicImage() {
        // An ImageBlock reaches the upstream API in the native
        // {type: image, source: {type: base64, media_type, data}} envelope, alongside the
        // text block in a typed-blocks content array.
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andExpect(content().string(containsString("\"type\":\"image\"")))
              .andExpect(content().string(containsString("\"media_type\":\"image/png\"")))
              .andExpect(content().string(containsString("\"data\":\"iVBORw0KGgo=\"")))
              .andExpect(content().string(containsString("\"type\":\"text\"")))
              .andExpect(content().string(containsString("\"text\":\"Describe this image\"")))
              .andRespond(withSuccess(anthropicSuccessBody("msg-img", "end_turn", "I see a small image.", 50, 8),
                      MediaType.APPLICATION_JSON));

        ChatRequest request = ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.builder()
                        .role("user")
                        .content(List.of(
                                new ContentBlock.TextBlock("Describe this image"),
                                new ContentBlock.ImageBlock("image/png", "iVBORw0KGgo=")))
                        .build()))
                .build();

        ChatResponse response = provider.chat(request);
        assertThat(response.getId()).isEqualTo("msg-img");

        server.verify();
    }

    @Test
    void chat_imageUrl_isForwardedAsAnthropicUrlSource() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(content().string(containsString("\"type\":\"url\"")))
              .andExpect(content().string(containsString("\"url\":\"https://example.com/sofa.jpg\"")))
              .andRespond(withSuccess(anthropicSuccessBody("msg-url", "end_turn", "A sofa.", 50, 3),
                      MediaType.APPLICATION_JSON));

        provider.chat(ChatRequest.builder()
                .model("claude-haiku-4-5")
                .messages(List.of(MultimodalMessage.builder().role("user")
                        .content(List.of(new ContentBlock.TextBlock("What is this?"),
                                new ContentBlock.ImageBlock(ContentBlock.ImageBlock.URL_MEDIA_TYPE,
                                        "https://example.com/sofa.jpg")))
                        .build()))
                .build());

        server.verify();
    }

    @Test
    void chat_userField_becomesAnthropicMetadataUserId() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(content().string(containsString("\"metadata\":{\"user_id\":\"customer-42\"}")))
              .andRespond(withSuccess(anthropicSuccessBody("msg-u", "end_turn", "ok", 5, 1),
                      MediaType.APPLICATION_JSON));

        provider.chat(ChatRequest.builder().model("claude-haiku-4-5")
                .messages(List.of(MultimodalMessage.user("hi"))).user("customer-42").build());

        server.verify();
    }

    @Test
    void chat_textOnlyMessage_keepsStringContentForm() {
        // A text-only message uses the string form of the content field, not the typed-blocks form.
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(method(HttpMethod.POST))
              .andExpect(content().string(containsString("\"content\":\"Hello\"")))
              .andRespond(withSuccess(anthropicSuccessBody("msg-txt", "end_turn", "Hi", 5, 2),
                      MediaType.APPLICATION_JSON));

        provider.chat(chatRequest("claude-sonnet-4-5", "Hello"));

        server.verify();
    }

    // -------------------------------------------------------------------------
    // listModels
    // -------------------------------------------------------------------------

    @Test
    void listModels_returnsModelsFromApi() {
        server.expect(requestTo(containsString("/v1/models")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {
                          "data": [
                            {"id": "claude-sonnet-4-5-20250514", "created_at": "2025-05-14T00:00:00Z"},
                            {"id": "claude-3-5-haiku-20241022", "created_at": "2024-10-22T00:00:00Z"}
                          ]
                        }
                        """, MediaType.APPLICATION_JSON));

        var models = provider.listModels();
        assertThat(models).hasSize(2);
        assertThat(models.get(0).id()).isEqualTo("claude-sonnet-4-5-20250514");
        assertThat(models.get(0).ownedBy()).isEqualTo("anthropic");
        assertThat(models.get(1).id()).isEqualTo("claude-3-5-haiku-20241022");
        server.verify();
    }

    @Test
    void listModels_throwsOnError() {
        server.expect(requestTo(containsString("/v1/models")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withServerError());

        assertThatThrownBy(() -> provider.listModels())
                .isInstanceOf(Exception.class);
        server.verify();
    }

    @Test
    void chat_withTools_sendsAnthropicToolsAndParsesToolUse() {
        // Tools go out as {name, input_schema}; tool_use blocks come back as tool calls
        // and stop_reason "tool_use" maps to "tool_calls".
        server.expect(requestTo(containsString("/v1/messages")))
                .andExpect(jsonPath("$.tools[0].name").value("get_weather"))
                .andExpect(jsonPath("$.tools[0].input_schema").exists())
                .andRespond(withSuccess("""
                        {"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-4-5",
                         "stop_reason":"tool_use",
                         "content":[{"type":"tool_use","id":"toolu_1","name":"get_weather","input":{"city":"Paris"}}],
                         "usage":{"input_tokens":5,"output_tokens":3}}
                        """, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.user("weather in Paris?")))
                .tools(List.of(ToolDefinition.builder().name("get_weather")
                        .description("Get weather").parameters(Map.of("type", "object")).build()))
                .build());

        server.verify();
        var calls = response.getChoices().get(0).getMessage().getToolCalls();
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).getName()).isEqualTo("get_weather");
        assertThat(calls.get(0).getArguments()).contains("Paris");
        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("tool_calls");
    }

    @Test
    void chat_toolResult_becomesUserToolResultBlock() {
        // A tool-role result becomes an Anthropic user message with a tool_result block.
        server.expect(requestTo(containsString("/v1/messages")))
                .andExpect(jsonPath("$.messages[-1:].role").value("user"))
                .andExpect(jsonPath("$.messages[-1:].content[0].type").value("tool_result"))
                .andExpect(jsonPath("$.messages[-1:].content[0].tool_use_id").value("toolu_1"))
                .andRespond(withSuccess("""
                        {"id":"m","type":"message","role":"assistant","model":"claude-sonnet-4-5",
                         "stop_reason":"end_turn","content":[{"type":"text","text":"Sunny."}],
                         "usage":{"input_tokens":1,"output_tokens":1}}
                        """, MediaType.APPLICATION_JSON));

        provider.chat(ChatRequest.builder()
                .model("claude-sonnet-4-5")
                .messages(List.of(
                        MultimodalMessage.user("weather?"),
                        MultimodalMessage.toolResult("toolu_1", "sunny")))
                .build());

        server.verify();
    }

    @Test
    void chat_anImageInAToolResult_staysInTheToolResult() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(jsonPath("$.messages[1].content[0].type").value("tool_result"))
              .andExpect(jsonPath("$.messages[1].content[0].content[0].type").value("text"))
              .andExpect(jsonPath("$.messages[1].content[0].content[1].type").value("image"))
              .andExpect(jsonPath("$.messages[1].content[0].content[1].source.media_type").value("image/png"))
              .andRespond(withSuccess(anthropicSuccessBody("msg-img", "end_turn", "a cat", 5, 1),
                      MediaType.APPLICATION_JSON));

        MultimodalMessage result = MultimodalMessage.builder().role("tool").toolCallId("toolu_1")
                .content(List.of(new ContentBlock.TextBlock("screenshot"),
                        new ContentBlock.ImageBlock("image/png", "AAAA", null)))
                .build();
        provider.chat(ChatRequest.builder().model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.user("What is on screen?"), result)).build());

        server.verify();
        assertThat(provider.takesImagesInToolResults()).isTrue();
    }

    @Test
    void chat_parallelToolCallsFalse_isDisableParallelToolUse() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(jsonPath("$.tool_choice.type").value("auto"))
              .andExpect(jsonPath("$.tool_choice.disable_parallel_tool_use").value(true))
              .andRespond(withSuccess(anthropicSuccessBody("msg-p", "end_turn", "ok", 5, 1), MediaType.APPLICATION_JSON));

        provider.chat(ChatRequest.builder().model("claude-sonnet-4-5")
                .messages(List.of(MultimodalMessage.user("hi")))
                .tools(List.of(ToolDefinition.builder().name("f").parameters(Map.of("type", "object")).build()))
                .parallelToolCalls(false).build());

        server.verify();
        assertThat(provider.canDisableParallelToolCalls()).isTrue();
    }

    // -------- reasoning effort from another API as extended thinking --------

    private static ChatRequest effort(String model, String effort) {
        return ChatRequest.builder().model(model).messages(List.of(MultimodalMessage.user("Think it through.")))
                .reasoningEffort(effort).build();
    }

    @Test
    void chat_reasoningEffort_isExtendedThinking_withRoomLeftForTheAnswer() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(jsonPath("$.thinking.type").value("enabled"))
              .andExpect(jsonPath("$.thinking.budget_tokens").value(4096))
              .andExpect(jsonPath("$.max_tokens").value(4096 + 2000))
              .andRespond(withSuccess(anthropicSuccessBody("msg-t", "end_turn", "ok", 5, 1), MediaType.APPLICATION_JSON));

        provider.chat(effort("claude-sonnet-4-5", "medium").toBuilder().maxTokens(2000).build());

        server.verify();
        assertThat(provider.takesReasoningEffort()).isTrue();
    }

    @Test
    void chat_eachEffortHasItsBudget() {
        for (var level : java.util.Map.of("low", 1024, "high", 16384, "xhigh", 32000).entrySet()) {
            server.expect(requestTo(containsString("/v1/messages")))
                  .andExpect(jsonPath("$.thinking.budget_tokens").value(level.getValue()))
                  .andRespond(withSuccess(anthropicSuccessBody("msg-t", "end_turn", "ok", 5, 1), MediaType.APPLICATION_JSON));
            provider.chat(effort("claude-opus-4-1", level.getKey()));
            server.verify();
            server.reset();
        }
    }

    @Test
    void chat_aModelWithoutThinking_isSentNoThinking() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andExpect(jsonPath("$.thinking").doesNotExist())
              .andRespond(withSuccess(anthropicSuccessBody("msg-t", "end_turn", "ok", 5, 1), MediaType.APPLICATION_JSON));

        provider.chat(effort("claude-3-5-haiku-20241022", "high"));

        server.verify();
    }

    @Test
    void chat_effortWithATemperatureThinkingCannotTake_isRefused() {
        assertThatThrownBy(() -> provider.chat(effort("claude-sonnet-4-5", "high").toBuilder().temperature(0.2).build()))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("temperature");
        assertThatThrownBy(() -> provider.chat(effort("claude-sonnet-4-5", "high").toBuilder().topP(0.5).build()))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("top_p");
    }

    @Test
    void chat_anEffortThinkingDoesNotKnow_isRefused() {
        assertThatThrownBy(() -> provider.chat(effort("claude-sonnet-4-5", "extreme")))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("extreme");
    }

    @Test
    void chat_thinkingTokensAreTheReasoningPartOfTheUsage() {
        server.expect(requestTo(containsString("/v1/messages")))
              .andRespond(withSuccess("""
                      {"id":"msg-u","type":"message","role":"assistant","model":"claude-sonnet-4-5","stop_reason":"end_turn",
                       "content":[{"type":"thinking","thinking":"Let me see.","signature":"sig"},{"type":"text","text":"42"}],
                       "usage":{"input_tokens":10,"output_tokens":300,"output_tokens_details":{"thinking_tokens":280}}}
                      """, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(effort("claude-sonnet-4-5", "low"));

        assertThat(response.getUsage().getReasoningTokens()).isEqualTo(280);
        assertThat(response.getChoices().get(0).getMessage().textContent()).contains("42");
    }
}
