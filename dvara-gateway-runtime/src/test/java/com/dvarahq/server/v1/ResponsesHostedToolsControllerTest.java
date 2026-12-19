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
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.filter.RequestPipeline;
import com.dvarahq.core.guardrail.StreamingResponseEnforcer;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.OpenAiResponsesBody;
import com.dvarahq.core.model.ResponsesEvent;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.routing.PriorityAdmissionController;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AuditResponseFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /v1/responses} with provider-run tools through the assembled controller: what the workspace setting
 * lets through to a direct route, and what the provider ran, on the audit record and the usage row, whole and streamed.
 */
@WebMvcTest(ResponsesController.class)
@Import(TestMetricsConfig.class)
@TestPropertySource(properties = "dvara.llm-gateway.responses.gateway-mcp-url=https://gw.example.com/mcp")
class ResponsesHostedToolsControllerTest {

    @Autowired
    MockMvc mockMvc;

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
    @MockitoBean WorkspaceRepository workspaces;

    /** The workspace the slice's test filter gives every call. */
    private static final String WORKSPACE = "test-workspace";

    private static final String REQUEST = """
            {"model": "gpt-5.5", "input": "Weather in Paris?", "store": false,
             "tools": [{"type": "web_search", "search_context_size": "low"}]}
            """;

    private static final String ANSWER = """
            {"id":"resp_7","object":"response","created_at":1760000000,"status":"completed","model":"gpt-5.5",
             "output":[{"type":"web_search_call","id":"ws_1","status":"completed",
                        "action":{"type":"search","query":"weather Paris"}},
                       {"type":"message","id":"msg_1","status":"completed","role":"assistant",
                        "content":[{"type":"output_text","text":"Sunny","annotations":[]}]}],
             "usage":{"input_tokens":50,"output_tokens":5,"total_tokens":55}}
            """;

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

    private void workspaceAllows(Object value) {
        when(workspaces.findById(WORKSPACE)).thenReturn(Optional.of(Workspace.builder().id(WORKSPACE)
                .metadata(value == null ? Map.of() : Map.of("responses.hosted_tools", value)).build()));
    }

    @Test
    void withNoSetting_webSearchIsRefusedAsBefore_andNothingIsSent() throws Exception {
        workspaceAllows(null);

        mockMvc.perform(post("/v1/responses")
                        .contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("unsupported_capability"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("responses.hosted_tools")));

        verify(dispatcher, never()).chat(any());
    }

    @Test
    void allowedWebSearch_goesOnUnchanged_andItsUseIsAuditedAndCounted() throws Exception {
        workspaceAllows(List.of("web_search"));
        when(dispatcher.chat(any())).thenAnswer(inv -> {
            ChatRequest r = inv.getArgument(0);
            ObjectNode answer = OpenAiResponsesBody.parseResponse(ANSWER);
            r.getOpenAiResponses().upstreamResponse(answer);
            return ChatResponse.builder().id("resp_7").model("gpt-5.5").created(1760000000L)
                    .choices(List.of(ChatResponse.Choice.builder().index(0)
                            .message(OpenAiResponsesBody.responseMessage(answer)).finishReason("stop").build()))
                    .usage(OpenAiResponsesBody.responseUsage(answer))
                    .build();
        });

        MvcResult result = mockMvc.perform(post("/v1/responses")
                        .contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.output[0].type").value("web_search_call"))
                .andExpect(jsonPath("$.output[1].content[0].text").value("Sunny"))
                .andReturn();

        org.mockito.ArgumentCaptor<ChatRequest> sent = org.mockito.ArgumentCaptor.forClass(ChatRequest.class);
        verify(dispatcher).chat(sent.capture());
        assertThat(sent.getValue().getResponsesApiOnly()).singleElement().asString().contains("web_search");
        var body = new ObjectMapper().readTree(sent.getValue().getOpenAiResponses()
                .governedJson(sent.getValue(), "gpt-5.5", false));
        assertThat(body.at("/tools/0/type").asText()).isEqualTo("web_search");
        assertThat(body.at("/tools/0/search_context_size").asText()).isEqualTo("low");

        assertHostedToolsAudited(result);
        verify(tokenUsageRepository).save(argThat(r -> r != null && r.getUnits() != null
                && Integer.valueOf(1).equals(r.getUnits().hostedToolCalls().get("web_search_call"))));
    }

    @Test
    void allowedWebSearch_streamed_itsUseIsAuditedAndCounted() throws Exception {
        workspaceAllows("web_search");
        String done = "{\"type\":\"response.output_item.done\",\"sequence_number\":1,\"output_index\":0,"
                + "\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_1\",\"status\":\"completed\","
                + "\"action\":{\"type\":\"search\",\"query\":\"weather Paris\"}}}";
        String completed = "{\"type\":\"response.completed\",\"sequence_number\":3,\"response\":"
                + new ObjectMapper().readTree(ANSWER) + "}";
        ChatResponse.Usage usage = OpenAiResponsesBody.responseUsage(new ObjectMapper().readTree(ANSWER));
        when(dispatcher.streamChat(any())).thenReturn(List.of(
                SseChunk.builder().model("gpt-5.5").responsesEvent(new ResponsesEvent("response.created",
                        "{\"type\":\"response.created\",\"sequence_number\":0,\"response\":{\"id\":\"resp_7\",\"output\":[]}}")).build(),
                SseChunk.builder().model("gpt-5.5").responsesEvent(new ResponsesEvent("response.output_item.done", done)).build(),
                SseChunk.builder().model("gpt-5.5").delta("Sunny").responsesEvent(new ResponsesEvent("response.output_text.delta",
                        "{\"type\":\"response.output_text.delta\",\"sequence_number\":2,\"item_id\":\"msg_1\",\"output_index\":1,"
                                + "\"content_index\":0,\"delta\":\"Sunny\"}")).build(),
                SseChunk.builder().model("gpt-5.5").done(true).finishReason("stop").usage(usage)
                        .responsesEvent(new ResponsesEvent("response.completed", completed)).build()).iterator());

        MvcResult started = mockMvc.perform(post("/v1/responses")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST.replace("\"store\": false", "\"store\": false, \"stream\": true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        String sse = mockMvc.perform(asyncDispatch(started)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(sse).contains("web_search_call").contains("response.completed");
        assertHostedToolsAudited(started);
        verify(tokenUsageRepository, timeout(2000)).save(argThat(r -> r != null && r.getUnits() != null
                && Integer.valueOf(1).equals(r.getUnits().hostedToolCalls().get("web_search_call"))));
    }

    @Test
    void anMcpServerAtTheGatewaysEndpoint_goesOn_andElsewhereIsRefused() throws Exception {
        workspaceAllows(List.of("mcp"));
        when(dispatcher.chat(any())).thenReturn(ChatResponse.builder().id("r").model("gpt-5.5")
                .choices(List.of(ChatResponse.Choice.builder().index(0)
                        .message(com.dvarahq.core.model.MultimodalMessage.assistant("ok")).finishReason("stop").build()))
                .usage(new ChatResponse.Usage(1, 1, 2)).build());
        String mcp = """
                {"model": "gpt-5.5", "input": "Find order 7",
                 "tools": [{"type": "mcp", "server_label": "dvara", "server_url": "%s", "require_approval": "never"}]}
                """;

        mockMvc.perform(post("/v1/responses")
                        .contentType(MediaType.APPLICATION_JSON).content(mcp.formatted("https://gw.example.com/mcp")))
                .andExpect(status().isOk());
        mockMvc.perform(post("/v1/responses")
                        .contentType(MediaType.APPLICATION_JSON).content(mcp.formatted("https://tools.example.org/mcp")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("own MCP endpoint")));

        verify(dispatcher, org.mockito.Mockito.times(1)).chat(any());
    }

    @SuppressWarnings("unchecked")
    private static void assertHostedToolsAudited(MvcResult result) {
        Object field = result.getRequest().getAttribute(AuditResponseFilter.ATTR_HOSTED_TOOLS);
        assertThat(field).isInstanceOf(Map.class);
        Map<String, Object> hosted = (Map<String, Object>) field;
        assertThat((Map<String, Integer>) hosted.get("counts")).containsExactly(Map.entry("web_search_call", 1));
        List<Map<String, Object>> uses = (List<Map<String, Object>>) hosted.get("uses");
        assertThat(uses).singleElement().satisfies(use -> assertThat(use)
                .containsEntry("type", "web_search_call").containsEntry("id", "ws_1").containsEntry("action", "search")
                .containsKey("query_sha256").doesNotContainValue("weather Paris"));
    }
}
