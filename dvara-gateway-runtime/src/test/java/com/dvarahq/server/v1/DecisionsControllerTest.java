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

import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.model.DecisionShape;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AuditResponseFilter;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(DecisionsController.class)
@Import(TestMetricsConfig.class)
class DecisionsControllerTest {

    @Autowired
    MockMvc mockMvc;

    @MockitoBean
    ProviderDispatcher dispatcher;

    @MockitoBean
    ChatExecutionService chatExecutionService;

    @MockitoBean
    RateLimiter rateLimiter;

    @BeforeEach
    void passThroughGovernance() {
        when(dispatcher.servesDecisions("typesafe/jev-latest")).thenReturn(true);
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> new ChatExecutionService.Prepared(
                        inv.getArgument(0), FilterContext.builder().build()));
    }

    private static DecisionResponse answered(String json, long in, long out) throws Exception {
        return DecisionResponse.builder()
                .body((ObjectNode) JsonMapper.instance().readTree(json))
                .inputTokens(in).outputTokens(out).usageReported(true).build();
    }

    private static final String ANSWER = """
            {"answers":{"refund":{"type":"noul","noul":0.91},
                        "tone":{"type":"choice","choice":"angry","probabilities":{"angry":0.7,"calm":0.3},"confidence":0.7},
                        "urgency":{"type":"score","score":2,"legend":{"0":"low"},"confidence":0.6}},
             "usage":{"input_tokens":120,"output_tokens":4},"provider_field":"kept"}
            """;

    private static final String CALL = """
            {"model":"typesafe/jev-latest","state":"Customer is furious and wants a refund",
             "questions":{"refund":{"type":"noul","instructions":"Wants a refund?"},
                          "tone":{"type":"choice","instructions":"Tone","criteria":{"angry":"a","calm":"c"}},
                          "urgency":{"type":"score","instructions":"How urgent","criteria":["low","mid","high"]}},
             "mode":"anything-the-provider-takes"}
            """;

    @Test
    void answersComeBackAsTheProviderGaveThem_meteredInInputTokens_andRecordedQuestionByQuestion() throws Exception {
        when(dispatcher.decide(any())).thenReturn(answered(ANSWER, 120, 4));

        MvcResult res = mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content(CALL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answers.refund.noul").value(0.91))
                .andExpect(jsonPath("$.answers.tone.choice").value("angry"))
                .andExpect(jsonPath("$.answers.urgency.score").value(2))
                .andExpect(jsonPath("$.provider_field").value("kept"))
                .andExpect(jsonPath("$.model").value("typesafe/jev-latest"))
                .andReturn();

        ArgumentCaptor<DecisionRequest> sent = ArgumentCaptor.forClass(DecisionRequest.class);
        verify(dispatcher).decide(sent.capture());
        assertThat(sent.getValue().getModel()).isEqualTo("typesafe/jev-latest");
        assertThat(sent.getValue().getBody().has("model")).isFalse();
        assertThat(sent.getValue().getBody().path("mode").asText()).isEqualTo("anything-the-provider-takes");
        assertThat(sent.getValue().getBody().path("questions").path("urgency").path("criteria").size()).isEqualTo(3);

        // Only the input tokens go on the ledger; output is free.
        verify(chatExecutionService).persistEmbeddingUsage(any(), any(), eq(120));
        verify(rateLimiter).reconcileTokens(any(), anyInt(), eq(120), any(Long.class));

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) res.getRequest().getAttribute(AuditResponseFilter.ATTR_DECISIONS);
        assertThat(audit).containsEntry("operation", "decisions").containsEntry("path", "/v1/decisions")
                .containsEntry("model", "typesafe/jev-latest").containsEntry("state_type", "text")
                .containsEntry("input_tokens", 120L).containsEntry("usage_source", "provider");
        assertThat(audit.get("state_sha256").toString()).hasSize(64);
        assertThat(audit.toString()).doesNotContain("furious").doesNotContain("Wants a refund");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> questions = (List<Map<String, Object>>) audit.get("questions");
        assertThat(questions).hasSize(3);
        assertThat(questions.get(0)).containsEntry("id", "refund").containsEntry("type", "noul").containsEntry("answer", 0.91);
        assertThat(questions.get(1)).containsEntry("answer", "angry").containsEntry("confidence", 0.7);
        assertThat(questions.get(2)).containsEntry("answer", 2).containsEntry("confidence", 0.6);
    }

    @Test
    void theSystemOnePathServesTheSameCall() throws Exception {
        when(dispatcher.decide(any())).thenReturn(answered(ANSWER, 120, 4));

        MvcResult res = mockMvc.perform(post("/v1/systemone").contentType(MediaType.APPLICATION_JSON).content(CALL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answers.refund.noul").value(0.91))
                .andReturn();

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) res.getRequest().getAttribute(AuditResponseFilter.ATTR_DECISIONS);
        assertThat(audit).containsEntry("path", "/v1/systemone");
    }

    @Test
    void theStateIsWhatTheInputChecksRead_andARedactionReachesTheProvider_leavingTheJsonAroundIt() throws Exception {
        when(dispatcher.servesDecisions("typesafe/jev-latest")).thenReturn(true);
        when(chatExecutionService.prepare(any(), any(), any(), any())).thenAnswer(inv -> {
            ChatRequest view = inv.getArgument(0);
            List<MultimodalMessage> redacted = new ArrayList<>();
            for (MultimodalMessage m : view.getMessages()) {
                String t = m.textContent();
                redacted.add(t == null ? m : MultimodalMessage.user(t.replace("jane@example.com", "[EMAIL]")));
            }
            return new ChatExecutionService.Prepared(view.toBuilder().messages(redacted).build(),
                    FilterContext.builder().build());
        });
        when(dispatcher.decide(any())).thenReturn(answered("{\"answers\":{}}", 10, 0));

        mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"model":"typesafe/jev-latest",
                         "state":{"from":"jane@example.com","amount":42,"lines":["hello","mail jane@example.com"]},
                         "questions":{"q":{"type":"noul","instructions":"spam?"}}}
                        """))
                .andExpect(status().isOk());

        ArgumentCaptor<ChatRequest> view = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(view.capture(), any(), any(), any());
        assertThat(view.getValue().getMessages()).extracting(MultimodalMessage::textContent)
                .containsExactly("jane@example.com", "hello", "mail jane@example.com");

        ArgumentCaptor<DecisionRequest> sent = ArgumentCaptor.forClass(DecisionRequest.class);
        verify(dispatcher).decide(sent.capture());
        assertThat(sent.getValue().getBody().get("state").toString())
                .isEqualTo("{\"from\":\"[EMAIL]\",\"amount\":42,\"lines\":[\"hello\",\"mail [EMAIL]\"]}");
    }

    @Test
    void imagesAreShownToTheInputChecks_andTheProviderHeadersArePassedOn() throws Exception {
        when(dispatcher.decide(any())).thenReturn(answered("{\"answers\":{}}", 10, 0));

        mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON)
                        .header("TypeSafe-Danger-Zone-Images", "true")
                        .header("X-Other", "not passed")
                        .content("""
                                {"model":"typesafe/jev-latest","state":"a form",
                                 "questions":{"q":{"type":"box","instructions":"the signature"}},
                                 "assets":["https://example.com/form.png","data:image/jpeg;base64,/9j/AAAA",{"url":"iVBORw0KGgo="}]}
                                """))
                .andExpect(status().isOk());

        ArgumentCaptor<ChatRequest> view = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(view.capture(), any(), any(), any());
        List<ContentBlock> imageBlocks = view.getValue().getMessages().getLast().getContent();
        assertThat(imageBlocks).containsExactly(
                new ContentBlock.ImageBlock(ContentBlock.ImageBlock.URL_MEDIA_TYPE, "https://example.com/form.png"),
                new ContentBlock.ImageBlock("image/jpeg", "/9j/AAAA"),
                new ContentBlock.ImageBlock("image/png", "iVBORw0KGgo="));

        ArgumentCaptor<DecisionRequest> sent = ArgumentCaptor.forClass(DecisionRequest.class);
        verify(dispatcher).decide(sent.capture());
        assertThat(sent.getValue().getHeaders()).containsOnlyKeys("TypeSafe-Danger-Zone-Images");
        assertThat(sent.getValue().getBody().path("assets").size()).isEqualTo(3);
    }

    @Test
    void aModelNoProviderServesIsRefused_beforeAnyCheckOrCall() throws Exception {
        mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"model":"gpt-4o","state":"s","questions":{"q":{"type":"noul","instructions":"?"}}}
                        """))
                .andExpect(status().isBadRequest());
        verify(dispatcher, never()).decide(any());
        verifyNoInteractions(chatExecutionService);
    }

    @Test
    void aCallWithoutStateOrQuestionsIsRefused() throws Exception {
        for (String bad : List.of(
                "{\"model\":\"typesafe/jev-latest\",\"questions\":{\"q\":{\"type\":\"noul\"}}}",
                "{\"model\":\"typesafe/jev-latest\",\"state\":\"s\"}",
                "{\"model\":\"typesafe/jev-latest\",\"state\":\"s\",\"questions\":{}}",
                "{\"model\":\"typesafe/jev-latest\",\"state\":\"s\",\"questions\":{\"q\":\"noul\"}}",
                "{\"state\":\"s\",\"questions\":{\"q\":{\"type\":\"noul\"}}}",
                "[1,2]")) {
            mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content(bad))
                    .andExpect(status().isBadRequest());
        }
        verify(dispatcher, never()).decide(any());
    }

    @Test
    void anAnswerTheProviderLeftOut_isRecordedAsUnanswered_andASpanListOnlyCounted() throws Exception {
        DecisionRequest sent = DecisionRequest.builder().model("m").body((ObjectNode) JsonMapper.instance().readTree("""
                {"state":"s","questions":{"a":{"type":"noul"},"b":{"type":"locate"}}}
                """)).build();
        DecisionResponse got = answered("""
                {"answers":[{"id":"b","type":"locate","spans":[{"text":"secret words","start":0}]}]}
                """, 0, 0).toBuilder().usageReported(false).build();

        Map<String, Object> fields = DecisionsController.auditFields(sent, "/v1/decisions", 0, got);

        assertThat(fields).containsEntry("usage_source", "none");
        assertThat(fields.toString()).doesNotContain("secret words");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> qs = (List<Map<String, Object>>) fields.get("questions");
        assertThat(qs.get(0)).containsEntry("id", "a").containsEntry("answered", false);
        assertThat(qs.get(1)).containsEntry("answer", Map.of("spans", 1));
    }

    // -------------------------------------------------------------------------
    // OpenAI's shape
    // -------------------------------------------------------------------------

    private static final String OPENAI_CALL = """
            {"model":"gpt-6-luna",
             "instructions":"You triage support tickets",
             "input":[{"type":"message","role":"user",
                       "content":[{"type":"input_text","text":"Customer is furious, mail jane@example.com"},
                                  {"type":"input_image","image_url":"https://example.com/receipt.png","detail":"low"}]},
                      {"type":"input_text","text":"Order 42"}],
             "questions":[{"name":"refund","type":"predicate","description":"Wants a refund?"},
                          {"name":"tone","type":"choice","description":"Tone",
                           "choices":[{"value":"angry","description":"a"},{"value":"calm","description":"c"}]},
                          {"name":"urgency","type":"score","description":"How urgent","levels":3,"label":"urgency"}],
             "safety_identifier":"user-1","prompt_cache_key":"triage"}
            """;

    private static final String OPENAI_ANSWER = """
            {"answers":[{"name":"refund","type":"predicate","probability":0.93,"confidence":0.9},
                        {"name":"tone","type":"choice","choice":"angry","probabilities":{"angry":0.8,"calm":0.2},
                         "confidence":0.8},
                        {"name":"urgency","type":"score","score":2,"confidence":0.6}],
             "usage":{"input_tokens":42,"output_tokens":3}}
            """;

    private void servedInOpenAisShape() {
        when(dispatcher.servesDecisions("gpt-6-luna")).thenReturn(true);
        when(dispatcher.decisionShapes("gpt-6-luna")).thenReturn(Set.of(DecisionShape.OPENAI));
    }

    @Test
    void openAisShape_goesToTheProviderAsWritten_meteredInInputTokens_andRecordedByQuestionName() throws Exception {
        servedInOpenAisShape();
        when(dispatcher.decide(any())).thenReturn(answered(OPENAI_ANSWER, 42, 3));

        MvcResult res = mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON)
                        .header("TypeSafe-Danger-Zone-Images", "true").content(OPENAI_CALL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answers[0].probability").value(0.93))
                .andExpect(jsonPath("$.answers[1].choice").value("angry"))
                .andExpect(jsonPath("$.model").value("gpt-6-luna"))
                .andReturn();

        ArgumentCaptor<DecisionRequest> sent = ArgumentCaptor.forClass(DecisionRequest.class);
        verify(dispatcher).decide(sent.capture());
        assertThat(sent.getValue().getShape()).isEqualTo(DecisionShape.OPENAI);
        assertThat(sent.getValue().getModel()).isEqualTo("gpt-6-luna");
        ObjectNode expected = (ObjectNode) JsonMapper.instance().readTree(OPENAI_CALL);
        expected.remove("model");
        assertThat(sent.getValue().getBody()).isEqualTo(expected);
        // System One's provider headers are not OpenAI's.
        assertThat(sent.getValue().getHeaders()).isEmpty();

        verify(chatExecutionService).persistEmbeddingUsage(any(), any(), eq(42));
        verify(rateLimiter).reconcileTokens(any(), anyInt(), eq(42), any(Long.class));

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) res.getRequest().getAttribute(AuditResponseFilter.ATTR_DECISIONS);
        assertThat(audit).containsEntry("shape", "openai").containsEntry("model", "gpt-6-luna")
                .containsEntry("state_type", "array").containsEntry("images", 1).containsEntry("input_tokens", 42L);
        assertThat(audit.get("state_sha256").toString()).hasSize(64);
        assertThat(audit.toString()).doesNotContain("furious").doesNotContain("Wants a refund");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> questions = (List<Map<String, Object>>) audit.get("questions");
        assertThat(questions).extracting(q -> q.get("id")).containsExactly("refund", "tone", "urgency");
        assertThat(questions.get(0)).containsEntry("type", "predicate").containsEntry("answer", 0.93)
                .containsEntry("confidence", 0.9);
        assertThat(questions.get(1)).containsEntry("answer", "angry");
        assertThat(questions.get(2)).containsEntry("answer", 2);
    }

    @Test
    void openAisShape_theInputChecksReadEveryTextAndImage_andARedactionReachesTheProvider() throws Exception {
        servedInOpenAisShape();
        when(chatExecutionService.prepare(any(), any(), any(), any())).thenAnswer(inv -> {
            ChatRequest view = inv.getArgument(0);
            List<MultimodalMessage> redacted = new ArrayList<>();
            for (MultimodalMessage m : view.getMessages()) {
                String t = m.textContent();
                redacted.add(t == null ? m : MultimodalMessage.user(t.replace("jane@example.com", "[EMAIL]")));
            }
            return new ChatExecutionService.Prepared(view.toBuilder().messages(redacted).build(),
                    FilterContext.builder().build());
        });
        when(dispatcher.decide(any())).thenReturn(answered(OPENAI_ANSWER, 42, 3));

        mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content(OPENAI_CALL))
                .andExpect(status().isOk());

        ArgumentCaptor<ChatRequest> view = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(view.capture(), any(), any(), any());
        List<MultimodalMessage> messages = view.getValue().getMessages();
        assertThat(messages.subList(0, 3)).extracting(MultimodalMessage::textContent).containsExactly(
                "You triage support tickets", "Customer is furious, mail jane@example.com", "Order 42");
        assertThat(messages.getLast().getContent()).containsExactly(
                new ContentBlock.ImageBlock(ContentBlock.ImageBlock.URL_MEDIA_TYPE, "https://example.com/receipt.png"));
        // A question's description is not read, as a System One question's instructions are not.
        assertThat(messages).extracting(MultimodalMessage::textContent).doesNotContain("Wants a refund?");

        ArgumentCaptor<DecisionRequest> sent = ArgumentCaptor.forClass(DecisionRequest.class);
        verify(dispatcher).decide(sent.capture());
        ObjectNode body = sent.getValue().getBody();
        assertThat(body.at("/input/0/content/0/text").asText()).isEqualTo("Customer is furious, mail [EMAIL]");
        assertThat(body.at("/input/0/content/1/image_url").asText()).isEqualTo("https://example.com/receipt.png");
        assertThat(body.at("/input/1/text").asText()).isEqualTo("Order 42");
        assertThat(body.path("instructions").asText()).isEqualTo("You triage support tickets");
        assertThat(body.toString()).doesNotContain("jane@example.com");
    }

    @Test
    void openAisShape_withTextInput_andATopLevelImageItem_isReadToo() throws Exception {
        servedInOpenAisShape();
        when(dispatcher.decide(any())).thenReturn(answered("{\"answers\":[]}", 5, 0));

        mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"model":"gpt-6-luna","input":"is this spam?",
                         "questions":[{"name":"spam","type":"predicate"}]}
                        """))
                .andExpect(status().isOk());
        mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"model":"gpt-6-luna",
                         "input":[{"type":"input_image","image_url":"data:image/jpeg;base64,/9j/AAAA"}],
                         "questions":[{"name":"cat","type":"predicate"}]}
                        """))
                .andExpect(status().isOk());

        ArgumentCaptor<ChatRequest> view = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService, org.mockito.Mockito.times(2)).prepare(view.capture(), any(), any(), any());
        assertThat(view.getAllValues().get(0).getMessages()).extracting(MultimodalMessage::textContent)
                .containsExactly("is this spam?");
        assertThat(view.getAllValues().get(1).getMessages().getLast().getContent())
                .containsExactly(new ContentBlock.ImageBlock("image/jpeg", "/9j/AAAA"));
    }

    @Test
    void aCallInAShapeTheModelDoesNotTake_isRefusedNamingBothShapes_beforeAnyCheckOrCall() throws Exception {
        servedInOpenAisShape();
        when(dispatcher.decisionShapes("typesafe/jev-latest")).thenReturn(Set.of(DecisionShape.SYSTEM_ONE));

        mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content(CALL.replace(
                        "typesafe/jev-latest", "gpt-6-luna")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("OpenAI"),
                        org.hamcrest.Matchers.containsString("System One"))));
        mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content(OPENAI_CALL.replace(
                        "gpt-6-luna", "typesafe/jev-latest")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"));

        verify(dispatcher, never()).decide(any());
        verifyNoInteractions(chatExecutionService);
    }

    @Test
    void openAisShapeOnTheSystemOnePath_isRefused_pointingAtDecisions() throws Exception {
        servedInOpenAisShape();

        mockMvc.perform(post("/v1/systemone").contentType(MediaType.APPLICATION_JSON).content(OPENAI_CALL))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"))
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("/v1/decisions")));

        verify(dispatcher, never()).decide(any());
        verifyNoInteractions(chatExecutionService);
    }

    @Test
    void anOpenAiShapedCallWithoutInputOrNamedQuestionsIsRefused() throws Exception {
        servedInOpenAisShape();
        for (String bad : List.of(
                "{\"input\":\"x\",\"questions\":[{\"name\":\"q\"}]}",
                "{\"model\":\"gpt-6-luna\",\"input\":\"\",\"questions\":[{\"name\":\"q\"}]}",
                "{\"model\":\"gpt-6-luna\",\"input\":[],\"questions\":[{\"name\":\"q\"}]}",
                "{\"model\":\"gpt-6-luna\",\"input\":\"x\"}",
                "{\"model\":\"gpt-6-luna\",\"input\":\"x\",\"questions\":[]}",
                "{\"model\":\"gpt-6-luna\",\"input\":\"x\",\"questions\":{\"q\":{\"type\":\"predicate\"}}}",
                "{\"model\":\"gpt-6-luna\",\"input\":\"x\",\"questions\":[{\"type\":\"predicate\"}]}",
                "{\"model\":\"gpt-6-luna\",\"input\":\"x\",\"questions\":[{\"name\":\"q\"},{\"name\":\"q\"}]}",
                "{\"model\":\"gpt-6-luna\",\"input\":\"x\",\"instructions\":7,\"questions\":[{\"name\":\"q\"}]}")) {
            mockMvc.perform(post("/v1/decisions").contentType(MediaType.APPLICATION_JSON).content(bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("invalid_request"));
        }
        verify(dispatcher, never()).decide(any());
    }
}
