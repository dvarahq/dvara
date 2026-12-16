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
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.OcrRequest;
import com.dvarahq.core.model.OcrResponse;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AuditResponseFilter;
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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(OcrController.class)
@Import(TestMetricsConfig.class)
class OcrControllerTest {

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
        when(dispatcher.servesOcr("mistral-ocr-latest")).thenReturn(true);
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> new ChatExecutionService.Prepared(
                        inv.getArgument(0), FilterContext.builder().build()));
        when(chatExecutionService.governOutput(any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(1));
    }

    private static OcrResponse twoPages(Integer processed) {
        return OcrResponse.builder()
                .model("mistral-ocr-2505")
                .pages(List.of(
                        new OcrResponse.Page(0, "# Invoice", List.of(new OcrResponse.Image("img-0", 1, 2, 3, 4, null)),
                                new OcrResponse.Dimensions(200, 2200, 1700)),
                        new OcrResponse.Page(1, "Total: 42", List.of(), null)))
                .pagesProcessed(processed)
                .docSizeBytes(999L)
                .build();
    }

    @Test
    void readsTheDocument_meteredInThePagesTheProviderProcessed_andRecordedWithoutTheText() throws Exception {
        when(dispatcher.ocr(any())).thenReturn(twoPages(2));

        MvcResult res = mockMvc.perform(post("/v1/ocr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"document_url\","
                                + "\"document_url\":\"https://example.com/invoice.pdf\"},\"pages\":[0,1,1]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("mistral-ocr-2505"))
                .andExpect(jsonPath("$.pages.length()").value(2))
                .andExpect(jsonPath("$.pages[0].markdown").value("# Invoice"))
                .andExpect(jsonPath("$.pages[0].images[0].id").value("img-0"))
                .andExpect(jsonPath("$.pages[0].dimensions.dpi").value(200))
                .andExpect(jsonPath("$.pages[1].index").value(1))
                .andExpect(jsonPath("$.usage_info.pages_processed").value(2))
                .andExpect(jsonPath("$.usage_info.doc_size_bytes").value(999))
                .andReturn();

        ArgumentCaptor<OcrRequest> sent = ArgumentCaptor.forClass(OcrRequest.class);
        verify(dispatcher).ocr(sent.capture());
        assertThat(sent.getValue().getPages()).containsExactly(0, 1);
        assertThat(sent.getValue().getDocument().url()).isEqualTo("https://example.com/invoice.pdf");

        // Two distinct pages were asked for, so two are planned before the call.
        assertThat(res.getRequest().getAttribute(UsageUnits.PLANNED_ATTRIBUTE)).isEqualTo(UsageUnits.ofPages(2));
        verify(chatExecutionService).persistUnitUsage(any(), any(), eq(UsageUnits.ofPages(2)));

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) res.getRequest().getAttribute(AuditResponseFilter.ATTR_OCR);
        assertThat(audit).containsEntry("operation", "ocr").containsEntry("document_type", "document_url")
                .containsEntry("pages_requested", 2).containsEntry("pages_source", "provider").containsEntry("pages", 2)
                .containsKey("document_sha256");
        assertThat(audit.toString()).doesNotContain("Invoice").doesNotContain("example.com");
    }

    @Test
    void withoutAPageCountFromTheProvider_thePagesReturnedAreBilled_andNothingIsPlanned() throws Exception {
        when(dispatcher.ocr(any())).thenReturn(twoPages(null));

        MvcResult res = mockMvc.perform(post("/v1/ocr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"image_url\","
                                + "\"image_url\":\"data:image/png;base64,AAAA\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.usage_info.pages_processed").value(2))
                .andReturn();

        assertThat(res.getRequest().getAttribute(UsageUnits.PLANNED_ATTRIBUTE)).isNull();
        verify(chatExecutionService).persistUnitUsage(any(), any(), eq(UsageUnits.ofPages(2)));
        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) res.getRequest().getAttribute(AuditResponseFilter.ATTR_OCR);
        assertThat(audit).containsEntry("pages_source", "returned").containsEntry("document_inline", true);
    }

    @Test
    void theTextReadRunsThroughTheOutputChecks() throws Exception {
        when(dispatcher.ocr(any())).thenReturn(twoPages(2));
        when(chatExecutionService.governOutput(any(), any(), any(), any())).thenAnswer(inv -> {
            ChatResponse out = inv.getArgument(1);
            return out.toBuilder().choices(List.of(
                    ChatResponse.Choice.builder().index(0).finishReason("stop")
                            .message(MultimodalMessage.builder().role("assistant")
                                    .content(List.of(new ContentBlock.TextBlock("[REDACTED]"))).build())
                            .build(),
                    out.getChoices().get(1))).build();
        });

        mockMvc.perform(post("/v1/ocr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"document_url\","
                                + "\"document_url\":\"https://example.com/a.pdf\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pages[0].markdown").value("[REDACTED]"))
                .andExpect(jsonPath("$.pages[1].markdown").value("Total: 42"));
    }

    @Test
    void aModelThatReadsNoDocumentsIsRefusedBeforeAnyCheckOrCall() throws Exception {
        mockMvc.perform(post("/v1/ocr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"gpt-4o\",\"document\":{\"type\":\"document_url\","
                                + "\"document_url\":\"https://example.com/a.pdf\"}}"))
                .andExpect(status().isBadRequest());
        verify(dispatcher, never()).ocr(any());
        verifyNoInteractions(chatExecutionService);
    }

    @Test
    void aFieldTheGatewayCannotGovernIsRefused() throws Exception {
        mockMvc.perform(post("/v1/ocr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"document_url\","
                                + "\"document_url\":\"https://example.com/a.pdf\"},"
                                + "\"document_annotation_format\":{\"type\":\"json_schema\"}}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(chatExecutionService);
    }

    @Test
    void badDocumentsAndPagesAreRefused() throws Exception {
        for (String body : List.of(
                "{\"model\":\"mistral-ocr-latest\"}",
                "{\"document\":{\"type\":\"document_url\",\"document_url\":\"https://e.com/a.pdf\"}}",
                "{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"pdf\"}}",
                "{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"document_url\",\"document_url\":\"file:///etc/passwd\"}}",
                "{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"file\"}}",
                "{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"document_url\",\"document_url\":\"https://e.com/a.pdf\"},\"pages\":[-1]}",
                "{\"model\":\"mistral-ocr-latest\",\"document\":{\"type\":\"document_url\",\"document_url\":\"https://e.com/a.pdf\"},\"pages\":[]}")) {
            mockMvc.perform(post("/v1/ocr").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        verify(dispatcher, never()).ocr(any());
    }
}
