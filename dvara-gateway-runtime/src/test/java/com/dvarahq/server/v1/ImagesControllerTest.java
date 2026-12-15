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

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import com.dvarahq.core.model.MultimodalMessage;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ImagesController.class)
@Import(TestMetricsConfig.class)
class ImagesControllerTest {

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
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> new ChatExecutionService.Prepared(
                        inv.getArgument(0), FilterContext.builder().build()));
    }

    @Test
    void aGenerationIsGovernedMeteredAsImagesAndHashedForTheRecord() throws Exception {
        when(dispatcher.generateImages(any())).thenReturn(ImageResponse.builder()
                .created(1L)
                .data(List.of(new ImageResponse.Image("aGVsbG8=", null, null),
                        new ImageResponse.Image("d29ybGQ=", null, null)))
                .size("1024x1024")
                .quality("high")
                .usage(new ImageResponse.Usage(50, 4160, 4210, 0))
                .build());

        MvcResult result = mockMvc.perform(post("/v1/images/generations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"gpt-image-1\",\"prompt\":\"a red bicycle\",\"n\":2,\"quality\":\"high\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].b64_json").value("aGVsbG8="))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.usage.total_tokens").value(4210))
                .andExpect(jsonPath("$.size").value("1024x1024"))
                .andReturn();

        ArgumentCaptor<ChatRequest> governed = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(governed.capture(), any(), any(), any());
        assertThat(governed.getValue().getMessages()).singleElement()
                .satisfies(m -> assertThat(m.getContent().getFirst().textContent()).isEqualTo("a red bicycle"));

        ArgumentCaptor<ChatResponse.Usage> usage = ArgumentCaptor.forClass(ChatResponse.Usage.class);
        verify(chatExecutionService).persistImageUsage(any(), any(), usage.capture());
        assertThat(usage.getValue().getTotalTokens()).isEqualTo(4210);
        assertThat(usage.getValue().getUnits().images()).isEqualTo(2);
        assertThat(usage.getValue().getUnits().imageSize()).isEqualTo("1024x1024");
        assertThat(usage.getValue().getUnits().imageQuality()).isEqualTo("high");
        verify(rateLimiter).reconcileTokens(any(), anyInt(), eq(4210), anyLong());

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_IMAGES);
        assertThat(audit).containsEntry("operation", "generation").containsEntry("n", 2).containsEntry("images", 2);
        assertThat(audit.get("image_sha256")).isEqualTo(List.of(sha256("aGVsbG8="), sha256("d29ybGQ=")));
        assertThat(audit.toString()).doesNotContain("aGVsbG8=").doesNotContain("a red bicycle");
    }

    @Test
    void whatTheModelDrawsFromIsTheGovernedPrompt() throws Exception {
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    ChatRequest in = inv.getArgument(0);
                    return new ChatExecutionService.Prepared(in.toBuilder()
                            .messages(List.of(MultimodalMessage.user("a portrait of [PERSON]")))
                            .build(), FilterContext.builder().build());
                });
        when(dispatcher.generateImages(any())).thenReturn(ImageResponse.builder()
                .data(List.of(new ImageResponse.Image(null, "https://files.example/1.png", null))).build());

        MvcResult result = mockMvc.perform(post("/v1/images/generations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"dall-e-3\",\"prompt\":\"a portrait of Jane Roe\",\"response_format\":\"url\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].url").value("https://files.example/1.png"))
                .andReturn();

        ArgumentCaptor<ImageRequest> sent = ArgumentCaptor.forClass(ImageRequest.class);
        verify(dispatcher).generateImages(sent.capture());
        assertThat(sent.getValue().getPrompt()).isEqualTo("a portrait of [PERSON]");
        assertThat(sent.getValue().getResponseFormat()).isEqualTo("url");
        verify(rateLimiter, never()).reconcileTokens(anyString(), anyInt(), anyInt(), anyLong());

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_IMAGES);
        assertThat(audit).containsEntry("images_as_urls", 1).containsEntry("image_sha256", List.of());
    }

    @Test
    void noModelMeansOpenAisDefault() throws Exception {
        when(dispatcher.generateImages(any())).thenReturn(ImageResponse.builder().data(List.of()).build());

        mockMvc.perform(post("/v1/images/generations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"a cat\"}"))
                .andExpect(status().isOk());

        ArgumentCaptor<ImageRequest> sent = ArgumentCaptor.forClass(ImageRequest.class);
        verify(dispatcher).generateImages(sent.capture());
        assertThat(sent.getValue().getModel()).isEqualTo(ImagesController.DEFAULT_MODEL);
    }

    @Test
    void aModelNoProviderDrawsWithIsRefused() throws Exception {
        when(dispatcher.generateImages(any())).thenThrow(
                new GatewayException("NO_PROVIDER", "No provider configured for image generation model: gpt-4o"));

        mockMvc.perform(post("/v1/images/generations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"gpt-4o\",\"prompt\":\"a cat\"}"))
                .andExpect(status().isBadRequest());

        verify(chatExecutionService, never()).persistImageUsage(any(), any(), any());
    }

    @Test
    void aStreamedRequestIsRefusedBeforeAnyCheckOrCall() throws Exception {
        mockMvc.perform(post("/v1/images/generations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"gpt-image-1\",\"prompt\":\"a cat\",\"stream\":true}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
    }

    @Test
    void aMissingPromptIsRefused() throws Exception {
        mockMvc.perform(post("/v1/images/generations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"gpt-image-1\"}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
    }

    /** A one-pixel PNG, as an upload. */
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");

    @Test
    void anEditChecksThePromptAndEachImageAsAVisionMessage_andHashesTheInputs() throws Exception {
        when(dispatcher.editImages(any())).thenReturn(ImageResponse.builder()
                .data(List.of(new ImageResponse.Image("aGVsbG8=", null, null)))
                .usage(new ImageResponse.Usage(400, 4160, 4560, 388))
                .build());

        MvcResult result = mockMvc.perform(multipart("/v1/images/edits")
                        .file(new MockMultipartFile("image[]", "a.png", "image/png", PNG))
                        .file(new MockMultipartFile("image[]", "b.png", "application/octet-stream", PNG))
                        .file(new MockMultipartFile("mask", "m.png", "image/png", PNG))
                        .param("model", "gpt-image-1")
                        .param("prompt", "put both in one picture")
                        .param("n", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.usage.input_tokens_details.image_tokens").value(388))
                .andReturn();

        ArgumentCaptor<ChatRequest> governed = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(governed.capture(), any(), any(), any());
        List<ContentBlock> parts = governed.getValue().getMessages().getFirst().getContent();
        assertThat(parts).hasSize(3);
        assertThat(parts.get(0).textContent()).isEqualTo("put both in one picture");
        assertThat(parts.get(1)).isInstanceOfSatisfying(ContentBlock.ImageBlock.class,
                b -> assertThat(b.mediaType()).isEqualTo("image/png"));

        ArgumentCaptor<ImageRequest> sent = ArgumentCaptor.forClass(ImageRequest.class);
        verify(dispatcher).editImages(sent.capture());
        assertThat(sent.getValue().getImages()).hasSize(2)
                .allSatisfy(f -> assertThat(f.contentType()).isEqualTo("image/png"));
        assertThat(sent.getValue().getMask()).isNotNull();
        assertThat(sent.getValue().getN()).isEqualTo(1);

        ArgumentCaptor<ChatResponse.Usage> usage = ArgumentCaptor.forClass(ChatResponse.Usage.class);
        verify(chatExecutionService).persistImageUsage(any(), any(), usage.capture());
        assertThat(usage.getValue().getUnits().imageInputTokens()).isEqualTo(388);
        assertThat(usage.getValue().getUnits().images()).isEqualTo(1);

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_IMAGES);
        String pngHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(PNG));
        assertThat(audit).containsEntry("operation", "edit")
                .containsEntry("input_image_sha256", List.of(pngHash, pngHash))
                .containsEntry("mask_sha256", pngHash);
    }

    @Test
    void anUploadThatIsNotAnImageIsRefusedBeforeAnyCheckOrCall() throws Exception {
        mockMvc.perform(multipart("/v1/images/edits")
                        .file(new MockMultipartFile("image", "a.png", "image/png", "not an image".getBytes()))
                        .param("model", "gpt-image-1")
                        .param("prompt", "brighter"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
        verify(chatExecutionService, never()).prepare(any(), any(), any(), any());
    }

    @Test
    void anEditWithoutAPromptIsRefused() throws Exception {
        mockMvc.perform(multipart("/v1/images/edits")
                        .file(new MockMultipartFile("image", "a.png", "image/png", PNG))
                        .param("model", "gpt-image-1"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
    }

    @Test
    void aVariationTakesOneImageAndNoPrompt() throws Exception {
        when(dispatcher.createImageVariations(any())).thenReturn(ImageResponse.builder()
                .data(List.of(new ImageResponse.Image(null, "https://files.example/v.png", null),
                        new ImageResponse.Image(null, "https://files.example/w.png", null)))
                .build());

        mockMvc.perform(multipart("/v1/images/variations")
                        .file(new MockMultipartFile("image", "a.png", "image/png", PNG))
                        .param("n", "2")
                        .param("size", "256x256"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));

        ArgumentCaptor<ChatRequest> governed = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(governed.capture(), any(), any(), any());
        assertThat(governed.getValue().getMessages().getFirst().getContent())
                .singleElement().isInstanceOf(ContentBlock.ImageBlock.class);

        ArgumentCaptor<ImageRequest> sent = ArgumentCaptor.forClass(ImageRequest.class);
        verify(dispatcher).createImageVariations(sent.capture());
        assertThat(sent.getValue().getModel()).isEqualTo(ImagesController.DEFAULT_MODEL);
        assertThat(sent.getValue().getPrompt()).isNull();
        assertThat(sent.getValue().getSize()).isEqualTo("256x256");

        ArgumentCaptor<ChatResponse.Usage> usage = ArgumentCaptor.forClass(ChatResponse.Usage.class);
        verify(chatExecutionService).persistImageUsage(any(), any(), usage.capture());
        assertThat(usage.getValue().getUnits().images()).isEqualTo(2);
        assertThat(usage.getValue().getUnits().imageSize()).isEqualTo("256x256");
    }

    @Test
    void aVariationOfTwoImagesIsRefused() throws Exception {
        mockMvc.perform(multipart("/v1/images/variations")
                        .file(new MockMultipartFile("image", "a.png", "image/png", PNG))
                        .file(new MockMultipartFile("image", "b.png", "image/png", PNG)))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
    }

    @Test
    void imageTypesAreKnownByTheirBytes() {
        assertThat(ImagesController.imageType(PNG)).isEqualTo("image/png");
        assertThat(ImagesController.imageType(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0})).isEqualTo("image/jpeg");
        assertThat(ImagesController.imageType("RIFF\0\0\0\0WEBPVP8 ".getBytes())).isEqualTo("image/webp");
        assertThat(ImagesController.imageType("GIF89a".getBytes())).isNull();
        assertThat(ImagesController.imageType(new byte[0])).isNull();
    }

    private static String sha256(String b64) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(b64)));
    }

    /** What the endpoint planned, as the request filters would find it when the checks run. */
    private final java.util.concurrent.atomic.AtomicReference<Object> plannedAtPrepare =
            new java.util.concurrent.atomic.AtomicReference<>();

    private void recordWhatWasPlanned() {
        when(chatExecutionService.prepare(any(), any(), any(), any())).thenAnswer(inv -> {
            plannedAtPrepare.set(((jakarta.servlet.http.HttpServletRequest) inv.getArgument(1))
                    .getAttribute(com.dvarahq.core.metering.UsageUnits.PLANNED_ATTRIBUTE));
            return new ChatExecutionService.Prepared(inv.getArgument(0), FilterContext.builder().build());
        });
    }

    private com.dvarahq.core.metering.UsageUnits planned() {
        assertThat(plannedAtPrepare.get()).isInstanceOf(com.dvarahq.core.metering.UsageUnits.class);
        return (com.dvarahq.core.metering.UsageUnits) plannedAtPrepare.get();
    }

    @Test
    void aGenerationPlansTheImagesItAsksFor_beforeTheChecksRun() throws Exception {
        recordWhatWasPlanned();
        when(dispatcher.generateImages(any())).thenReturn(ImageResponse.builder()
                .data(List.of(new ImageResponse.Image("aGVsbG8=", null, null))).build());

        mockMvc.perform(post("/v1/images/generations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"gpt-image-1\",\"prompt\":\"a red bicycle\",\"n\":3,"
                                + "\"size\":\"1024x1536\",\"quality\":\"high\"}"))
                .andExpect(status().isOk());

        assertThat(planned().images()).isEqualTo(3);
        assertThat(planned().imageSize()).isEqualTo("1024x1536");
        assertThat(planned().imageQuality()).isEqualTo("high");
    }

    @Test
    void aGenerationThatNamesNoNumberPlansOneImage() throws Exception {
        recordWhatWasPlanned();
        when(dispatcher.generateImages(any())).thenReturn(ImageResponse.builder()
                .data(List.of(new ImageResponse.Image("aGVsbG8=", null, null))).build());

        mockMvc.perform(post("/v1/images/generations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"dall-e-3\",\"prompt\":\"a red bicycle\"}"))
                .andExpect(status().isOk());

        assertThat(planned().images()).isEqualTo(1);
        assertThat(planned().imageSize()).isNull();
    }

    @Test
    void anEditAndAVariationPlanTheirImagesToo() throws Exception {
        recordWhatWasPlanned();
        when(dispatcher.editImages(any())).thenReturn(ImageResponse.builder()
                .data(List.of(new ImageResponse.Image("aGVsbG8=", null, null))).build());
        when(dispatcher.createImageVariations(any())).thenReturn(ImageResponse.builder()
                .data(List.of(new ImageResponse.Image("aGVsbG8=", null, null))).build());

        mockMvc.perform(multipart("/v1/images/edits")
                        .file(new MockMultipartFile("image", "a.png", "image/png", PNG))
                        .param("model", "gpt-image-1").param("prompt", "add a hat")
                        .param("n", "2").param("size", "1024x1024").param("quality", "medium"))
                .andExpect(status().isOk());
        assertThat(planned().images()).isEqualTo(2);
        assertThat(planned().imageQuality()).isEqualTo("medium");

        mockMvc.perform(multipart("/v1/images/variations")
                        .file(new MockMultipartFile("image", "a.png", "image/png", PNG))
                        .param("model", "dall-e-2").param("size", "512x512"))
                .andExpect(status().isOk());
        assertThat(planned().images()).isEqualTo(1);
        assertThat(planned().imageSize()).isEqualTo("512x512");
    }
}
