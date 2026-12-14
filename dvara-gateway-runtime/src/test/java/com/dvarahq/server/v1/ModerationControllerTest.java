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
import com.dvarahq.core.model.ModerationRequest;
import com.dvarahq.core.model.ModerationResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ChatExecutionService;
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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ModerationController.class)
@Import(TestMetricsConfig.class)
class ModerationControllerTest {

    @Autowired
    MockMvc mockMvc;

    @MockitoBean
    ProviderDispatcher dispatcher;

    @MockitoBean
    ChatExecutionService chatExecutionService;

    @BeforeEach
    void passThroughGovernance() {
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> new ChatExecutionService.Prepared(
                        inv.getArgument(0), FilterContext.builder().build()));
        when(dispatcher.moderate(any())).thenAnswer(inv -> {
            ModerationRequest r = inv.getArgument(0);
            return ModerationResponse.builder()
                    .id("modr-1")
                    .model(r.getModel())
                    .results(List.of(Map.of("flagged", true,
                            "categories", Map.of("violence", true),
                            "category_scores", Map.of("violence", 0.9))))
                    .build();
        });
    }

    @Test
    void aStringInputIsGovernedAndRelayedAsAString() throws Exception {
        mockMvc.perform(post("/v1/moderations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"omni-moderation-latest\",\"input\":\"some text\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("modr-1"))
                .andExpect(jsonPath("$.model").value("omni-moderation-latest"))
                .andExpect(jsonPath("$.results[0].flagged").value(true))
                .andExpect(jsonPath("$.results[0].category_scores.violence").value(0.9));

        ArgumentCaptor<ChatRequest> governed = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(governed.capture(), any(), any(), any());
        assertThat(governed.getValue().getMessages()).hasSize(1);
        ArgumentCaptor<ModerationRequest> sent = ArgumentCaptor.forClass(ModerationRequest.class);
        verify(dispatcher).moderate(sent.capture());
        assertThat(sent.getValue().getInput()).isEqualTo("some text");
    }

    @Test
    void noModelMeansOpenAisDefault() throws Exception {
        mockMvc.perform(post("/v1/moderations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":[\"a\",\"b\"]}"))
                .andExpect(status().isOk());

        ArgumentCaptor<ModerationRequest> sent = ArgumentCaptor.forClass(ModerationRequest.class);
        verify(dispatcher).moderate(sent.capture());
        assertThat(sent.getValue().getModel()).isEqualTo(ModerationController.DEFAULT_MODEL);
        assertThat(sent.getValue().getInput()).isEqualTo(List.of("a", "b"));
    }

    @Test
    void whatTheModelSeesIsTheGovernedText() throws Exception {
        // A filter that redacts rewrites the governed request; the rewritten text is what is sent on.
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    ChatRequest in = inv.getArgument(0);
                    return new ChatExecutionService.Prepared(in.toBuilder()
                            .messages(List.of(MultimodalMessage.user("mail [EMAIL]"), MultimodalMessage.user("b")))
                            .build(), FilterContext.builder().build());
                });

        mockMvc.perform(post("/v1/moderations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":[\"mail a@b.example\",\"b\"]}"))
                .andExpect(status().isOk());

        ArgumentCaptor<ModerationRequest> sent = ArgumentCaptor.forClass(ModerationRequest.class);
        verify(dispatcher).moderate(sent.capture());
        assertThat(sent.getValue().getInput()).isEqualTo(List.of("mail [EMAIL]", "b"));
    }

    @Test
    void multiPartInputIsRefusedBeforeAnyProviderCall() throws Exception {
        mockMvc.perform(post("/v1/moderations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":[{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://x.example/a.png\"}}]}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
    }

    @Test
    void missingInputIsRefused() throws Exception {
        mockMvc.perform(post("/v1/moderations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"omni-moderation-latest\"}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
    }
}
