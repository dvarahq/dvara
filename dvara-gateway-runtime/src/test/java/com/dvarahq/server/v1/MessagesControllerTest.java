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
package com.dvarahq.server.v1;

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.cache.ResponseCache;
import com.dvarahq.core.cost.CostCalculationService;
import com.dvarahq.core.cost.CostEstimator;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.filter.RequestPipeline;
import com.dvarahq.core.guardrail.StreamingResponseEnforcer;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.ToolCall;
import com.dvarahq.core.model.ToolCallDelta;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.routing.PriorityAdmissionController;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ProviderDispatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /v1/messages} through the assembled controller, on the same execution line as chat.
 * These check the translation both ways and Anthropic's stream events; the governance line itself is
 * tested where it lives.
 */
@WebMvcTest(MessagesController.class)
@Import(TestMetricsConfig.class)
class MessagesControllerTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @MockitoBean ProviderDispatcher dispatcher;
    @MockitoBean RequestPipeline requestPipeline;
    @MockitoBean ResponseCache responseCache;
    @MockitoBean com.dvarahq.core.metering.TokenUsageRepository tokenUsageRepository;
    @MockitoBean CostCalculationService costCalculationService;
    @MockitoBean CostEstimator costEstimator;
    @MockitoBean PiiEnforcer piiEnforcer;
    @MockitoBean RateLimiter rateLimiter;
    @MockitoBean StreamingResponseEnforcer streamingResponseEnforcer;
    @MockitoBean AuditWriter auditWriter;
    @MockitoBean PriorityAdmissionController priorityAdmissionController;
    @MockitoBean com.dvarahq.core.metering.WorkspaceUsageListener usageListener;
    @MockitoBean com.dvarahq.core.metering.CallOutcomeListener outcomeListener;

    @BeforeEach
    void setUp() {
        when(responseCache.get(any())).thenReturn(Optional.empty());
        when(requestPipeline.preDispatch(any(ChatRequest.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(requestPipeline.postDispatch(any(ChatRequest.class), any(ChatResponse.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(1));
        when(piiEnforcer.stripForCache(any(ChatRequest.class), any())).thenAnswer(i -> i.getArgument(0));
        when(piiEnforcer.detokenizeResponse(any(ChatResponse.class), any(ChatRequest.class), any())).thenAnswer(i -> i.getArgument(0));
        when(streamingResponseEnforcer.wrap(any(), any())).thenAnswer(i -> i.getArgument(0));
        when(streamingResponseEnforcer.wrap(any(), any(), any())).thenAnswer(i -> i.getArgument(0));
    }

    private static MockHttpServletRequestBuilder messages(String body) {
        return post("/v1/messages")
                .header("anthropic-version", "2023-06-01")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    // -------- non-streaming --------

    @Test
    void aTextReplyComesBackAsAnAnthropicMessage() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("Paris", "stop",
                ChatResponse.Usage.builder().promptTokens(100).completionTokens(3).totalTokens(103)
                        .cachedInputTokens(60).cacheWriteTokens(10).build()));

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "messages": [{"role": "user", "content": "Capital of France?"}]}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("message"))
                .andExpect(jsonPath("$.role").value("assistant"))
                .andExpect(jsonPath("$.content[0].type").value("text"))
                .andExpect(jsonPath("$.content[0].text").value("Paris"))
                .andExpect(jsonPath("$.stop_reason").value("end_turn"))
                // Anthropic counts fresh input apart from cache reads and writes.
                .andExpect(jsonPath("$.usage.input_tokens").value(30))
                .andExpect(jsonPath("$.usage.cache_read_input_tokens").value(60))
                .andExpect(jsonPath("$.usage.cache_creation_input_tokens").value(10))
                .andExpect(jsonPath("$.usage.output_tokens").value(3));
    }

    @Test
    void theSystemPromptIsASystemMessageNotUserContent() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("ok", "stop", null));

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "system": [{"type": "text", "text": "You are terse."}, {"type": "text", "text": "Answer in French."}],
                         "messages": [{"role": "user", "content": "hi"}]}
                        """))
                .andExpect(status().isOk());

        ChatRequest sent = sentRequest();
        assertThat(sent.getMessages().get(0).getRole()).isEqualTo("system");
        // One block per block, so governed text can be written back where it came from.
        assertThat(sent.getMessages().get(0).getContent()).containsExactly(
                new ContentBlock.TextBlock("You are terse."), new ContentBlock.TextBlock("Answer in French."));
        assertThat(sent.getMessages().get(1).getRole()).isEqualTo("user");
        assertThat(sent.getMessages().get(1).textContent()).isEqualTo("hi");
    }

    @Test
    void aSystemMessageInsideMessagesIsASystemMessageAtItsPlace() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("ok", "stop", null));

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "messages": [{"role": "user", "content": "hi"},
                                      {"role": "system", "content": [{"type": "text", "text": "Be brief."}]},
                                      {"role": "user", "content": "again"}]}
                        """))
                .andExpect(status().isOk());

        List<MultimodalMessage> sent = sentRequest().getMessages();
        assertThat(sent).extracting(MultimodalMessage::getRole).containsExactly("user", "system", "user");
        assertThat(sent.get(1).getContent()).containsExactly(new ContentBlock.TextBlock("Be brief."));
        assertThat(sentRequest().needsAnthropic()).as("any provider can take a system message").isFalse();
    }

    @Test
    void aBlockTypeTheGatewayDoesNotReadIsCarriedForAnthropic_andCounted() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("ok", "stop", null));

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "messages": [{"role": "user", "content": [
                             {"type": "text", "text": "hi"}, {"type": "future_block", "x": 1}]}]}
                        """))
                .andExpect(status().isOk());

        ChatRequest sent = sentRequest();
        assertThat(sent.getMessages().get(0).getContent()).containsExactly(new ContentBlock.TextBlock("hi"));
        assertThat(sent.getAnthropic().body().raw().path("messages").get(0).path("content").get(1)
                .path("type").asText()).isEqualTo("future_block");
        assertThat(sent.getAnthropic().ignoredByOthers()).containsExactly("block:future_block");
        assertThat(sent.needsAnthropic()).as("another provider is served without it").isFalse();
        assertThat(meterRegistry.get("gateway_anthropic_opaque_blocks_total")
                .tag("direction", "request").tag("type", "future_block").counter().count()).isEqualTo(1.0);
    }

    @Test
    void aToolTurnIsCarriedAcrossWithItsArgumentsAndResult() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("done", "stop", null));

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "tools": [{"name": "read_file", "description": "Reads a file",
                                    "input_schema": {"type": "object", "properties": {"path": {"type": "string"}}}}],
                         "tool_choice": {"type": "any"},
                         "messages": [
                           {"role": "user", "content": "Read a.txt"},
                           {"role": "assistant", "content": [
                              {"type": "text", "text": "Reading it."},
                              {"type": "tool_use", "id": "toolu_1", "name": "read_file", "input": {"path": "a.txt", "lines": [1, 2]}}]},
                           {"role": "user", "content": [
                              {"type": "tool_result", "tool_use_id": "toolu_1", "content": "hello"},
                              {"type": "tool_result", "tool_use_id": "toolu_2", "content": [{"type": "text", "text": "no such file"}], "is_error": true},
                              {"type": "text", "text": "Summarise it."}]}
                         ]}
                        """))
                .andExpect(status().isOk());

        ChatRequest sent = sentRequest();
        assertThat(sent.getTools()).singleElement().satisfies(t -> {
            assertThat(t.getName()).isEqualTo("read_file");
            assertThat(t.getParameters()).containsEntry("type", "object");
        });
        assertThat(sent.getToolChoice()).isEqualTo("required");
        List<MultimodalMessage> m = sent.getMessages();
        assertThat(m).extracting(MultimodalMessage::getRole).containsExactly("user", "assistant", "tool", "tool", "user");
        ToolCall call = m.get(1).getToolCalls().get(0);
        assertThat(call.getId()).isEqualTo("toolu_1");
        assertThat(call.getName()).isEqualTo("read_file");
        assertThat(call.getArguments()).isEqualTo("{\"path\":\"a.txt\",\"lines\":[1,2]}");
        assertThat(m.get(2).getToolCallId()).isEqualTo("toolu_1");
        assertThat(m.get(2).textContent()).isEqualTo("hello");
        assertThat(m.get(2).getToolError()).isNull();
        assertThat(m.get(3).getToolError()).isTrue();
        assertThat(m.get(4).textContent()).isEqualTo("Summarise it.");
    }

    @Test
    void aReplyWithAToolCallComesBackAsAToolUseBlock() throws Exception {
        ChatResponse withCall = ChatResponse.builder().id("c").model("claude-sonnet-4-5")
                .choices(List.of(ChatResponse.Choice.builder().index(0).finishReason("tool_calls")
                        .message(MultimodalMessage.builder().role("assistant")
                                .content(List.of(new ContentBlock.TextBlock("Let me look.")))
                                .toolCalls(List.of(ToolCall.builder().id("toolu_9").name("read_file")
                                        .arguments("{\"path\":\"b.txt\"}").build()))
                                .build()).build()))
                .build();
        when(dispatcher.chat(any())).thenReturn(withCall);

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "messages": [{"role": "user", "content": "Read b.txt"}]}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].type").value("text"))
                .andExpect(jsonPath("$.content[1].type").value("tool_use"))
                .andExpect(jsonPath("$.content[1].id").value("toolu_9"))
                .andExpect(jsonPath("$.content[1].input.path").value("b.txt"))
                .andExpect(jsonPath("$.stop_reason").value("tool_use"));
    }

    // -------- refusals --------

    @Test
    void noAnthropicVersionIsRefusedWithAStableReason() throws Exception {
        mockMvc.perform(post("/v1/messages").contentType(MediaType.APPLICATION_JSON).content("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100, "messages": [{"role": "user", "content": "hi"}]}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("error"))
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.code").value("unsupported_api_version"));
    }

    @Test
    void anUnknownAnthropicVersionIsRefused() throws Exception {
        mockMvc.perform(post("/v1/messages").header("anthropic-version", "2099-01-01")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100, "messages": [{"role": "user", "content": "hi"}]}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("unsupported_api_version"));
    }

    // -------- API version 2026-10-21 --------

    private static MockHttpServletRequestBuilder messages20261021(String body) {
        return post("/v1/messages")
                .header("anthropic-version", "2026-10-21")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    /** The current Anthropic SDKs send 2026-10-21; it was refused as an unknown version. */
    @Test
    void aRequestOn20261021IsServed() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("Paris", "stop",
                ChatResponse.Usage.builder().promptTokens(10).completionTokens(1).totalTokens(11).build()));

        mockMvc.perform(messages20261021("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "messages": [{"role": "user", "content": "Capital of France?"}]}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].text").value("Paris"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"temperature", "top_p", "top_k"})
    void aSamplingParameterOn20261021IsRefusedEvenAtItsDefault(String field) throws Exception {
        mockMvc.perform(messages20261021("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100, "%s": 1,
                         "messages": [{"role": "user", "content": "Hi"}]}
                        """.formatted(field)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("error"))
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString(field)));
        verify(dispatcher, never()).chat(any());
    }

    @Test
    void aSamplingParameterOn20230601IsStillServed() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("Hi", "stop",
                ChatResponse.Usage.builder().promptTokens(5).completionTokens(1).totalTokens(6).build()));
        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100, "temperature": 0.2,
                         "messages": [{"role": "user", "content": "Hi"}]}
                        """))
                .andExpect(status().isOk());
    }

    @Test
    void aDocumentInAnAssistantMessageOn20261021IsRefused() throws Exception {
        mockMvc.perform(messages20261021("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100, "messages": [
                          {"role": "user", "content": "Read this"},
                          {"role": "assistant", "content": [{"type": "document",
                            "source": {"type": "text", "media_type": "text/plain", "data": "x"}}]},
                          {"role": "user", "content": "And?"}]}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("messages.1.content.0")));
        verify(dispatcher, never()).chat(any());
    }

    @Test
    void citationsOnAUsersTextOn20261021AreRefused_alsoInsideASearchResult() throws Exception {
        String cited = """
                {"type": "text", "text": "quoted", "citations": [{"type": "char_location", "cited_text": "q",
                 "document_index": 0, "start_char_index": 0, "end_char_index": 1}]}""";
        mockMvc.perform(messages20261021("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "messages": [{"role": "user", "content": [%s]}]}
                        """.formatted(cited)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("messages.0.content.0.citations")));
        mockMvc.perform(messages20261021("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "messages": [{"role": "user", "content": [{"type": "search_result", "source": "s",
                           "title": "t", "content": [%s]}]}]}
                        """.formatted(cited)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("messages.0.content.0.content.0.citations")));
        verify(dispatcher, never()).chat(any());
    }

    /** What 2026-10-21 keeps: citations on Claude's own earlier text, and an empty citations array. */
    @Test
    void citationsOnAnAssistantsTextOn20261021AreServed() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("Yes", "stop",
                ChatResponse.Usage.builder().promptTokens(5).completionTokens(1).totalTokens(6).build()));
        mockMvc.perform(messages20261021("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100, "messages": [
                          {"role": "user", "content": [{"type": "text", "text": "Hi", "citations": []}]},
                          {"role": "assistant", "content": [{"type": "text", "text": "quoted",
                            "citations": [{"type": "char_location", "cited_text": "q", "document_index": 0,
                             "start_char_index": 0, "end_char_index": 1}]}]},
                          {"role": "user", "content": "Sure?"}]}
                        """))
                .andExpect(status().isOk());
    }

    @Test
    void anUnknownVersionNamesBothVersionsTheGatewaySpeaks() throws Exception {
        mockMvc.perform(post("/v1/messages").header("anthropic-version", "2099-01-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"claude-sonnet-4-5\",\"max_tokens\":1,\"messages\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("2023-06-01 and 2026-10-21")));
    }

    @Test
    void countTokensOn20261021AppliesTheSameRules() throws Exception {
        mockMvc.perform(post("/v1/messages/count_tokens").header("anthropic-version", "2026-10-21")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model": "claude-sonnet-4-5", "temperature": 0.5,
                                 "messages": [{"role": "user", "content": "Hi"}]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("temperature")));
    }

    @Test
    void aFieldTheGatewayCannotCarryIsRefusedNotDropped() throws Exception {
        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100, "container": "c1",
                         "messages": [{"role": "user", "content": "hi"}]}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("unsupported_capability"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("container")));
    }

    // -------- tool search --------

    private static final String TOOL_SEARCH_REQUEST = """
            {"model": "claude-sonnet-4-5", "max_tokens": 100%s,
             "tools": [{"type": "%s", "name": "tool_search"},
                       {"name": "get_weather", "description": "Weather for a city",
                        "input_schema": {"type": "object", "properties": {"city": {"type": "string"}}},
                        "defer_loading": true}],
             "messages": [
               {"role": "user", "content": "Weather in Paris?"},
               {"role": "assistant", "content": [
                 {"type": "server_tool_use", "id": "srvtoolu_1", "name": "tool_search_tool_regex", "input": {"pattern": "weather"}},
                 {"type": "tool_search_tool_result", "tool_use_id": "srvtoolu_1",
                  "content": {"type": "tool_search_tool_search_result",
                              "tool_references": [{"type": "tool_reference", "tool_name": "get_weather"}]}},
                 {"type": "tool_use", "id": "toolu_1", "name": "get_weather", "input": {"city": "Paris"}}]},
               {"role": "user", "content": [
                 {"type": "tool_result", "tool_use_id": "toolu_1",
                  "content": [{"type": "tool_reference", "tool_name": "get_weather"}, {"type": "text", "text": "Sunny"}]}]}]}
            """;

    private static String toolSearchRequest(String type, String extra) {
        return TOOL_SEARCH_REQUEST.formatted(extra, type);
    }

    /** The search tool, the deferred tool and the search's blocks reach an Anthropic provider as the caller sent them. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"tool_search_tool_regex_20251119", "tool_search_tool_bm25_20251119"})
    void aToolSearchToolIsAcceptedAndTheBodyGoesOnAsItCame(String type) throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("Sunny in Paris.", "stop", null));

        String request = toolSearchRequest(type, "");
        mockMvc.perform(messages(request)).andExpect(status().isOk());

        ChatRequest sent = sentRequest();
        assertThat(sent.getAnthropic().body().raw()).isEqualTo(JsonMapper.instance().readTree(request));
        assertThat(sent.getTools()).as("the search tool is no function for the gateway to describe")
                .extracting(com.dvarahq.core.model.ToolDefinition::getName).containsExactly("get_weather");
        assertThat(sent.needsAnthropic()).as("only Anthropic can run the search").isTrue();
        assertThat(sent.anthropicOnly()).containsExactly(
                "tools.0: tool search (" + type + ")", "tools.1.defer_loading on tool get_weather");
        assertThat(sent.getAnthropic().ignoredByOthers()).contains(
                "block:server_tool_use", "block:tool_search_tool_result", "block:tool_reference");
    }

    @Test
    void aToolSearchReplyComesBackWithItsSearchBlocks() throws Exception {
        String upstream = """
                {"id": "msg_1", "type": "message", "role": "assistant", "model": "claude-sonnet-4-5",
                 "content": [
                   {"type": "text", "text": "Searching."},
                   {"type": "server_tool_use", "id": "srvtoolu_2", "name": "tool_search_tool_bm25", "input": {"query": "weather"}},
                   {"type": "tool_search_tool_result", "tool_use_id": "srvtoolu_2",
                    "content": {"type": "tool_search_tool_search_result",
                                "tool_references": [{"type": "tool_reference", "tool_name": "get_weather"}]}},
                   {"type": "tool_use", "id": "toolu_2", "name": "get_weather", "input": {"city": "Paris"}}],
                 "stop_reason": "tool_use", "stop_sequence": null, "usage": {"input_tokens": 10, "output_tokens": 5}}
                """;
        when(dispatcher.chat(any())).thenAnswer(inv -> {
            ChatRequest req = inv.getArgument(0);
            req.getAnthropic().body().upstreamResponse(
                    com.dvarahq.core.model.AnthropicMessagesBody.parseResponse(upstream));
            MultimodalMessage message = MultimodalMessage.assistant("Searching.");
            message.setToolCalls(List.of(ToolCall.builder().id("toolu_2").name("get_weather")
                    .arguments("{\"city\":\"Paris\"}").build()));
            return ChatResponse.builder().id("msg_1").model("claude-sonnet-4-5").created(1)
                    .choices(List.of(ChatResponse.Choice.builder().index(0).message(message)
                            .finishReason("tool_calls").build())).build();
        });

        mockMvc.perform(messages(toolSearchRequest("tool_search_tool_bm25_20251119", "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[1].type").value("server_tool_use"))
                .andExpect(jsonPath("$.content[1].input.query").value("weather"))
                .andExpect(jsonPath("$.content[2].type").value("tool_search_tool_result"))
                .andExpect(jsonPath("$.content[2].content.tool_references[0].type").value("tool_reference"))
                .andExpect(jsonPath("$.content[2].content.tool_references[0].tool_name").value("get_weather"))
                .andExpect(jsonPath("$.content[3].type").value("tool_use"));
    }

    @Test
    void aStreamedToolSearchKeepsItsBlocks() throws Exception {
        List<String[]> upstream = List.of(
                new String[]{"message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_3\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude-sonnet-4-5\",\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}"},
                new String[]{"content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"server_tool_use\",\"id\":\"srvtoolu_3\",\"name\":\"tool_search_tool_regex\"}}"},
                new String[]{"content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"pattern\\\":\\\"weather\\\"}\"}}"},
                new String[]{"content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"},
                new String[]{"content_block_start", "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_search_tool_result\",\"tool_use_id\":\"srvtoolu_3\",\"content\":{\"type\":\"tool_search_tool_search_result\",\"tool_references\":[{\"type\":\"tool_reference\",\"tool_name\":\"get_weather\"}]}}}"},
                new String[]{"content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}"},
                new String[]{"message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":7}}"},
                new String[]{"message_stop", "{\"type\":\"message_stop\"}"});
        List<SseChunk> chunks = new ArrayList<>();
        for (int i = 0; i < upstream.size(); i++) {
            String[] e = upstream.get(i);
            boolean opaque = e[1].contains("\"index\":");
            chunks.add(SseChunk.builder().id("msg_3").model("claude-sonnet-4-5")
                    .anthropicEvent(new com.dvarahq.core.model.AnthropicEvent(e[0], e[1], opaque))
                    .finishReason(i == upstream.size() - 1 ? "stop" : null)
                    .done(i == upstream.size() - 1).build());
        }
        when(dispatcher.streamChat(any())).thenReturn(chunks.iterator());

        List<Map<String, Object>> events = stream(toolSearchRequest("tool_search_tool_regex_20251119", ", \"stream\": true"));

        assertThat(events).extracting(e -> e.get("type")).containsExactly(
                "message_start", "content_block_start", "content_block_delta", "content_block_stop",
                "content_block_start", "content_block_stop", "message_delta", "message_stop");
        assertThat(path(events.get(1), "content_block", "type")).isEqualTo("server_tool_use");
        assertThat(path(events.get(2), "delta", "partial_json")).isEqualTo("{\"pattern\":\"weather\"}");
        assertThat(path(events.get(4), "content_block", "type")).isEqualTo("tool_search_tool_result");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> references = (List<Map<String, Object>>) path(events.get(4), "content_block", "content", "tool_references");
        assertThat(references).containsExactly(Map.of("type", "tool_reference", "tool_name", "get_weather"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"mcp_toolset", "web_search_20250305"})
    void anotherServerToolIsStillRefused(String type) throws Exception {
        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "tools": [{"type": "%s", "name": "x", "mcp_server_name": "x"}],
                         "messages": [{"role": "user", "content": "hi"}]}
                        """.formatted(type)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("unsupported_capability"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString(type)));
        verify(dispatcher, never()).chat(any());
    }

    @Test
    void mcpServersIsStillRefused() throws Exception {
        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "mcp_servers": [{"type": "url", "url": "https://mcp.example.com", "name": "x"}],
                         "messages": [{"role": "user", "content": "hi"}]}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("unsupported_capability"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("mcp_servers")));
    }

    /** Whether a provider may take them is the dispatcher's call; the doorway carries them across. */
    @Test
    void thinkingTheBetaHeaderAndUnknownFieldsAreCarriedForAnthropic() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("4", "stop", null));

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 2000, "thinking": {"type": "enabled", "budget_tokens": 1024},
                         "top_k": 5, "context_management": {"edits": []},
                         "messages": [{"role": "user", "content": "hi"}]}
                        """).header("anthropic-beta", "interleaved-thinking-2025-05-14"))
                .andExpect(status().isOk());

        ChatRequest sent = sentRequest();
        assertThat(sent.getAnthropic().thinking()).containsEntry("type", "enabled").containsEntry("budget_tokens", 1024);
        assertThat(sent.getAnthropic().fields()).containsOnlyKeys("top_k", "context_management");
        assertThat(sent.getAnthropic().beta()).isEqualTo("interleaved-thinking-2025-05-14");
        assertThat(sent.needsAnthropic()).isTrue();
    }

    @Test
    void thinkingBlocksInAnAssistantTurnAreCarriedAsTheyCame() throws Exception {
        when(dispatcher.chat(any())).thenReturn(reply("ok", "stop", null));

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 2000,
                         "messages": [
                           {"role": "user", "content": "hi"},
                           {"role": "assistant", "content": [
                             {"type": "thinking", "thinking": "hmm", "signature": "sig"},
                             {"type": "redacted_thinking", "data": "opaque"},
                             {"type": "text", "text": "hello"}]},
                           {"role": "user", "content": "again"}]}
                        """))
                .andExpect(status().isOk());

        MultimodalMessage assistant = sentRequest().getMessages().get(1);
        assertThat(assistant.getContent()).containsExactly(
                new ContentBlock.ThinkingBlock("hmm", "sig"),
                new ContentBlock.RedactedThinkingBlock("opaque"),
                new ContentBlock.TextBlock("hello"));
    }

    @Test
    void aReplyWithThinkingComesBackWithItsBlocksFirst() throws Exception {
        when(dispatcher.chat(any())).thenReturn(ChatResponse.builder().id("c").model("claude-sonnet-4-5")
                .choices(List.of(ChatResponse.Choice.builder().index(0).finishReason("stop")
                        .message(MultimodalMessage.builder().role("assistant").content(List.of(
                                new ContentBlock.ThinkingBlock("hmm", "sig"),
                                new ContentBlock.RedactedThinkingBlock("opaque"),
                                new ContentBlock.TextBlock("4"))).build())
                        .build()))
                .build());

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 2000, "thinking": {"type": "enabled", "budget_tokens": 1024},
                         "messages": [{"role": "user", "content": "2+2?"}]}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].type").value("thinking"))
                .andExpect(jsonPath("$.content[0].thinking").value("hmm"))
                .andExpect(jsonPath("$.content[0].signature").value("sig"))
                .andExpect(jsonPath("$.content[1].type").value("redacted_thinking"))
                .andExpect(jsonPath("$.content[1].data").value("opaque"))
                .andExpect(jsonPath("$.content[2].text").value("4"));
    }

    @Test
    void aStreamedThinkingBlockIsThinkingAndSignatureDeltas() throws Exception {
        when(dispatcher.streamChat(any())).thenReturn(List.of(
                SseChunk.builder().id("c1").thinking(com.dvarahq.core.model.ThinkingDelta.text(0, "")).build(),
                SseChunk.builder().id("c1").thinking(com.dvarahq.core.model.ThinkingDelta.text(0, "hm")).build(),
                SseChunk.builder().id("c1").thinking(com.dvarahq.core.model.ThinkingDelta.text(0, "m")).build(),
                SseChunk.builder().id("c1").thinking(com.dvarahq.core.model.ThinkingDelta.signature(0, "sig")).build(),
                SseChunk.builder().id("c1").thinking(com.dvarahq.core.model.ThinkingDelta.redacted(1, "opaque")).build(),
                SseChunk.builder().id("c1").delta("4").finishReason("stop").done(true).build()).iterator());

        List<Map<String, Object>> events = stream("""
                {"model": "claude-sonnet-4-5", "max_tokens": 2000, "stream": true,
                 "thinking": {"type": "enabled", "budget_tokens": 1024},
                 "messages": [{"role": "user", "content": "2+2?"}]}
                """);

        List<Object> types = events.stream().map(e -> e.get("type")).toList();
        assertThat(types).containsExactly("message_start", "ping",
                "content_block_start", "content_block_delta", "content_block_delta", "content_block_delta",
                "content_block_stop",
                "content_block_start", "content_block_stop",
                "content_block_start", "content_block_delta", "content_block_stop",
                "message_delta", "message_stop");
        assertThat(path(events.get(2), "content_block", "type")).isEqualTo("thinking");
        assertThat(path(events.get(3), "delta", "thinking")).isEqualTo("hm");
        assertThat(path(events.get(5), "delta", "type")).isEqualTo("signature_delta");
        assertThat(path(events.get(5), "delta", "signature")).isEqualTo("sig");
        assertThat(path(events.get(7), "content_block", "type")).isEqualTo("redacted_thinking");
        assertThat(path(events.get(7), "content_block", "data")).isEqualTo("opaque");
        assertThat(path(events.get(9), "content_block", "type")).isEqualTo("text");
        assertThat(path(events.get(9), "index")).isEqualTo(2);
    }

    @Test
    void maxTokensIsRequired() throws Exception {
        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "messages": [{"role": "user", "content": "hi"}]}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("error"))
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
    }

    /** A governance refusal on this doorway has the status and code it has on chat, in Anthropic's envelope. */
    @Test
    void aPiiBlockIsRefusedWithTheSameCodeAsOnChat() throws Exception {
        when(requestPipeline.preDispatch(any(ChatRequest.class), any(FilterContext.class)))
                .thenThrow(new GatewayException("PII_DETECTED", "The request contains PII the policy blocks."));

        mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100,
                         "messages": [{"role": "user", "content": "my SSN is 123-45-6789"}]}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("error"))
                .andExpect(jsonPath("$.error.code").value("pii_detected"));
    }

    // -------- streaming --------

    @Test
    void aStreamedTextReplyEmitsAnthropicEvents() throws Exception {
        when(dispatcher.streamChat(any())).thenReturn(List.of(
                SseChunk.builder().id("c1").model("claude-sonnet-4-5").delta("Hel").build(),
                SseChunk.builder().id("c1").model("claude-sonnet-4-5").delta("lo").finishReason("stop").done(true)
                        .usage(ChatResponse.Usage.builder().promptTokens(12).completionTokens(2).totalTokens(14).build())
                        .build()).iterator());

        List<Map<String, Object>> events = stream("""
                {"model": "claude-sonnet-4-5", "max_tokens": 100, "stream": true,
                 "messages": [{"role": "user", "content": "hi"}]}
                """);

        assertThat(events).extracting(e -> e.get("type")).containsExactly(
                "message_start", "ping", "content_block_start", "content_block_delta", "content_block_delta",
                "content_block_stop", "message_delta", "message_stop");
        assertThat(path(events.get(3), "delta", "text")).isEqualTo("Hel");
        assertThat(path(events.get(6), "delta", "stop_reason")).isEqualTo("end_turn");
        assertThat(path(events.get(6), "usage", "output_tokens")).isEqualTo(2);
        assertThat(path(events.get(6), "usage", "input_tokens")).isEqualTo(12);
    }

    @Test
    void aStreamedToolCallIsAToolUseBlockWithJsonDeltas() throws Exception {
        when(dispatcher.streamChat(any())).thenReturn(List.of(
                SseChunk.builder().id("c1").delta("Looking.").build(),
                SseChunk.builder().id("c1").toolCalls(List.of(ToolCallDelta.open(0, "toolu_1", "read_file", "{\"pa"))).build(),
                SseChunk.builder().id("c1").toolCalls(List.of(ToolCallDelta.arguments(0, "th\":\"a.txt\"}"))).build(),
                SseChunk.builder().id("c1").finishReason("tool_calls").done(true).build()).iterator());

        List<Map<String, Object>> events = stream("""
                {"model": "claude-sonnet-4-5", "max_tokens": 100, "stream": true,
                 "messages": [{"role": "user", "content": "read a.txt"}]}
                """);

        assertThat(events).extracting(e -> e.get("type")).containsExactly(
                "message_start", "ping",
                "content_block_start", "content_block_delta", "content_block_stop",
                "content_block_start", "content_block_delta", "content_block_delta", "content_block_stop",
                "message_delta", "message_stop");
        assertThat(path(events.get(5), "content_block", "type")).isEqualTo("tool_use");
        assertThat(path(events.get(5), "content_block", "id")).isEqualTo("toolu_1");
        assertThat(events.get(5).get("index")).isEqualTo(1);
        assertThat(path(events.get(6), "delta", "type")).isEqualTo("input_json_delta");
        assertThat((String) path(events.get(6), "delta", "partial_json") + path(events.get(7), "delta", "partial_json"))
                .isEqualTo("{\"path\":\"a.txt\"}");
        assertThat(path(events.get(9), "delta", "stop_reason")).isEqualTo("tool_use");
    }

    /** The streaming guard's refusal is a terminal chunk; on this doorway it ends the message as a refusal. */
    @Test
    void aStreamRefusedByTheGuardEndsWithARefusal() throws Exception {
        when(dispatcher.streamChat(any())).thenReturn(List.of(
                SseChunk.builder().id("c1").finishReason("content_filter").done(true).build()).iterator());

        List<Map<String, Object>> events = stream("""
                {"model": "claude-sonnet-4-5", "max_tokens": 100, "stream": true,
                 "messages": [{"role": "user", "content": "hi"}]}
                """);

        assertThat(events).extracting(e -> e.get("type")).containsExactly(
                "message_start", "ping", "message_delta", "message_stop");
        assertThat(path(events.get(2), "delta", "stop_reason")).isEqualTo("refusal");
    }

    @Test
    void aStreamThatEndsBeforeItsFinishEndsWithAnErrorEvent() throws Exception {
        when(dispatcher.streamChat(any())).thenReturn(List.of(
                SseChunk.builder().id("c1").delta("Hel").build()).iterator());

        List<Map<String, Object>> events = stream("""
                {"model": "claude-sonnet-4-5", "max_tokens": 100, "stream": true,
                 "messages": [{"role": "user", "content": "hi"}]}
                """);

        assertThat(events.get(events.size() - 1).get("type")).isEqualTo("error");
        assertThat(events).extracting(e -> e.get("type")).doesNotContain("message_stop");
    }

    @Test
    void aStreamedCallIsMetered() throws Exception {
        when(dispatcher.streamChat(any())).thenReturn(List.of(
                SseChunk.builder().id("c1").model("claude-sonnet-4-5").delta("streaming output text")
                        .finishReason("stop").done(true).build()).iterator());

        stream("""
                {"model": "claude-sonnet-4-5", "max_tokens": 100, "stream": true,
                 "messages": [{"role": "user", "content": "hi"}]}
                """);

        verify(tokenUsageRepository, timeout(2000).times(1))
                .save(argThat(r -> r != null && "claude-sonnet-4-5".equals(r.getModel()) && r.getOutputTokens() > 0));
    }

    // -------- helpers --------

    private ChatRequest sentRequest() {
        ArgumentCaptor<ChatRequest> captor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(dispatcher).chat(captor.capture());
        return captor.getValue();
    }

    private List<Map<String, Object>> stream(String body) throws Exception {
        MvcResult started = mockMvc.perform(messages(body)).andExpect(request().asyncStarted()).andReturn();
        String sse = mockMvc.perform(asyncDispatch(started)).andReturn().getResponse().getContentAsString();
        List<Map<String, Object>> events = new ArrayList<>();
        for (String line : sse.split("\n")) {
            if (line.startsWith("data:")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> event = JsonMapper.instance().readValue(line.substring(5).trim(), Map.class);
                events.add(event);
            }
        }
        return events;
    }

    @SuppressWarnings("unchecked")
    private static Object path(Map<String, Object> event, String... keys) {
        Object at = event;
        for (String k : keys) {
            at = ((Map<String, Object>) at).get(k);
        }
        return at;
    }

    private static ChatResponse reply(String text, String finish, ChatResponse.Usage usage) {
        return ChatResponse.builder().id("c").model("claude-sonnet-4-5").object("chat.completion").created(1704067200L)
                .choices(List.of(ChatResponse.Choice.builder().index(0)
                        .message(MultimodalMessage.assistant(text)).finishReason(finish).build()))
                .usage(usage)
                .build();
    }

    /** SDKs send Accept: text/event-stream with a streamed request; a refusal must still reach them as JSON. */
    @Test
    void aRefusedStreamedRequest_isItsJsonError_whenTheClientAcceptsOnlyEventStreams() throws Exception {
        mockMvc.perform(post("/v1/messages").header("anthropic-version", "2099-01-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("""
                                {"model": "claude-sonnet-4-5", "max_tokens": 10, "stream": true,
                                 "messages": [{"role": "user", "content": "hi"}]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.type").value("error"));
    }

    @Test
    void theTokenPartsReachTheAccessLine() throws Exception {
        when(dispatcher.chat(any())).thenReturn(ChatResponse.builder().id("c").model("claude-sonnet-4-5").created(1)
                .choices(List.of(ChatResponse.Choice.builder().index(0)
                        .message(com.dvarahq.core.model.MultimodalMessage.assistant("ok")).finishReason("stop").build()))
                .usage(ChatResponse.Usage.builder().promptTokens(13000).completionTokens(20).totalTokens(13020)
                        .cachedInputTokens(12957).build()).build());

        var result = mockMvc.perform(messages("""
                        {"model": "claude-sonnet-4-5", "max_tokens": 100, "messages": [{"role": "user", "content": "hi"}]}
                        """))
                .andExpect(status().isOk()).andReturn();

        assertThat(result.getRequest().getAttribute(com.dvarahq.server.web.AccessLogFilter.ATTR_TOKENS_CACHED)).isEqualTo("12957");
    }
}
