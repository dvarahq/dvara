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
import com.dvarahq.core.metering.UsageUnits;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.RerankRequest;
import com.dvarahq.core.model.RerankResponse;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(RerankController.class)
@Import(TestMetricsConfig.class)
class RerankControllerTest {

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
        when(dispatcher.rerank(any())).thenAnswer(inv -> {
            RerankRequest r = inv.getArgument(0);
            return RerankResponse.builder()
                    .id("rr-1")
                    .model(r.getModel())
                    .results(List.of(new RerankResponse.Result(1, 0.91), new RerankResponse.Result(0, 0.12)))
                    .searches(1)
                    .build();
        });
    }

    @Test
    void theQueryAndEveryDocumentAreGovernedAndTheRankingComesBack() throws Exception {
        mockMvc.perform(post("/v1/rerank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"rerank-v3.5\",\"query\":\"capital of France\","
                                + "\"documents\":[\"Berlin is in Germany\",\"Paris is the capital of France\"],"
                                + "\"top_n\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("rr-1"))
                .andExpect(jsonPath("$.results[0].index").value(1))
                .andExpect(jsonPath("$.results[0].relevance_score").value(0.91))
                .andExpect(jsonPath("$.results[0].document").doesNotExist())
                .andExpect(jsonPath("$.meta.billed_units.search_units").value(1));

        ArgumentCaptor<ChatRequest> governed = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(governed.capture(), any(), any(), any());
        assertThat(governed.getValue().getMessages()).as("the query and both documents").hasSize(3);
        ArgumentCaptor<RerankRequest> sent = ArgumentCaptor.forClass(RerankRequest.class);
        verify(dispatcher).rerank(sent.capture());
        assertThat(sent.getValue().getQuery()).isEqualTo("capital of France");
        assertThat(sent.getValue().getDocuments()).containsExactly("Berlin is in Germany",
                "Paris is the capital of France");
        assertThat(sent.getValue().getTopN()).isEqualTo(2);
    }

    @Test
    void whatTheModelSeesIsTheGovernedText_andReturnedDocumentsAreTheGovernedOnes() throws Exception {
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    ChatRequest in = inv.getArgument(0);
                    return new ChatExecutionService.Prepared(in.toBuilder()
                            .messages(List.of(MultimodalMessage.user("who is [EMAIL]"),
                                    MultimodalMessage.user("a"), MultimodalMessage.user("mail [EMAIL]")))
                            .build(), FilterContext.builder().build());
                });

        mockMvc.perform(post("/v1/rerank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"rerank-v3.5\",\"query\":\"who is a@b.example\","
                                + "\"documents\":[\"a\",\"mail a@b.example\"],\"return_documents\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].document.text").value("mail [EMAIL]"));

        ArgumentCaptor<RerankRequest> sent = ArgumentCaptor.forClass(RerankRequest.class);
        verify(dispatcher).rerank(sent.capture());
        assertThat(sent.getValue().getQuery()).isEqualTo("who is [EMAIL]");
        assertThat(sent.getValue().getDocuments()).containsExactly("a", "mail [EMAIL]");
    }

    @Test
    void theCallIsMeteredInSearches_oneWhenTheProviderReportsNone() throws Exception {
        // doReturn, not when(...): re-stubbing with when() would call the answer set up above with no request.
        doReturn(RerankResponse.builder()
                .id("rr-2").model("rerank-v3.5")
                .results(List.of(new RerankResponse.Result(0, 0.5)))
                .build()).when(dispatcher).rerank(any());

        mockMvc.perform(post("/v1/rerank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"rerank-v3.5\",\"query\":\"q\",\"documents\":[\"d\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.billed_units.search_units").value(1));

        ArgumentCaptor<UsageUnits> units = ArgumentCaptor.forClass(UsageUnits.class);
        verify(chatExecutionService).persistUnitUsage(any(), any(), units.capture());
        assertThat(units.getValue().searches()).isEqualTo(1);
        assertThat(units.getValue().images()).isZero();
    }

    @Test
    void aRequestWithoutDocumentsIsRefusedBeforeAnyProviderCall() throws Exception {
        mockMvc.perform(post("/v1/rerank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"rerank-v3.5\",\"query\":\"q\",\"documents\":[]}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
    }

    @Test
    void aRequestWithoutAQueryIsRefused() throws Exception {
        mockMvc.perform(post("/v1/rerank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"rerank-v3.5\",\"documents\":[\"d\"]}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
    }
}
