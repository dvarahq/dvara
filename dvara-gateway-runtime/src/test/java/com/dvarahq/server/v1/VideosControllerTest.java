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
import com.dvarahq.core.model.VideoContentSink;
import com.dvarahq.core.model.VideoJob;
import com.dvarahq.core.model.VideoRequest;
import com.dvarahq.core.provider.LlmProvider;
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

import java.io.OutputStream;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(VideosController.class)
@Import(TestMetricsConfig.class)
class VideosControllerTest {

    static final String JOB_ID = "video_openai_vid_123";

    @Autowired
    MockMvc mockMvc;

    @MockitoBean
    ProviderDispatcher dispatcher;

    @MockitoBean
    ChatExecutionService chatExecutionService;

    @MockitoBean
    RateLimiter rateLimiter;

    @Autowired
    VideosController controller;

    LlmProvider provider = mock(LlmProvider.class);

    VideoJobs jobs() {
        return (VideoJobs) org.springframework.test.util.ReflectionTestUtils.getField(controller, "jobs");
    }

    @BeforeEach
    void passThroughGovernance() {
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> new ChatExecutionService.Prepared(
                        inv.getArgument(0), FilterContext.builder().build()));
        when(dispatcher.createVideo(any())).thenReturn(VideoJob.builder()
                .id("vid_123").model("sora-2").status("queued").progress(0).seconds("8").size("1280x720")
                .createdAt(10L).build());
        when(dispatcher.videoProvider("openai")).thenReturn(provider);
    }

    private void start() throws Exception {
        mockMvc.perform(post("/v1/videos")
                        .requestAttr("gateway.provider", "openai")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"sora-2\",\"prompt\":\"a red bicycle\",\"seconds\":8,\"size\":\"1280x720\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(JOB_ID))
                .andExpect(jsonPath("$.object").value("video"))
                .andExpect(jsonPath("$.status").value("queued"));
    }

    @Test
    void aJobIsGovernedAndStartedWithTheGovernedPrompt() throws Exception {
        start();

        ArgumentCaptor<ChatRequest> governed = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(governed.capture(), any(), any(), any());
        assertThat(governed.getValue().getMessages().getFirst().getContent().getFirst().textContent())
                .isEqualTo("a red bicycle");
        ArgumentCaptor<VideoRequest> sent = ArgumentCaptor.forClass(VideoRequest.class);
        verify(dispatcher).createVideo(sent.capture());
        assertThat(sent.getValue().getSeconds()).isEqualTo("8");
        assertThat(sent.getValue().getSize()).isEqualTo("1280x720");
        // Not completed yet, so nothing is metered.
        verify(chatExecutionService, never()).persistVideoUsage(any(), any(), any(), any());
    }

    @Test
    void anotherWorkspaceCannotSeeTheJob() throws Exception {
        // Every request in this test is the test key's, in its workspace; this job was started by another one.
        VideoJobs.Job foreign = jobs().add("vid_foreign", "openai", "sora-2", "another-workspace", "another-key");

        mockMvc.perform(get("/v1/videos/" + foreign.id)).andExpect(status().isNotFound());
        mockMvc.perform(get("/v1/videos/" + foreign.id + "/content")).andExpect(status().isNotFound());
        mockMvc.perform(delete("/v1/videos/" + foreign.id)).andExpect(status().isNotFound());
        mockMvc.perform(get("/v1/videos"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == '" + foreign.id + "')]").isEmpty());
        verify(provider, never()).getVideo(any(), any());
        verify(provider, never()).deleteVideo(any(), any());
    }

    @Test
    void aCompletedJobIsMeteredOnceInSecondsOfVideo() throws Exception {
        start();
        when(provider.getVideo("sora-2", "vid_123")).thenReturn(VideoJob.builder()
                .id("vid_123").status("completed").progress(100).seconds("8").size("1280x720").build());

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/v1/videos/" + JOB_ID))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("completed"))
                    .andExpect(jsonPath("$.id").value(JOB_ID));
        }

        ArgumentCaptor<UsageUnits> units = ArgumentCaptor.forClass(UsageUnits.class);
        verify(chatExecutionService, times(1)).persistVideoUsage(any(), any(), any(), units.capture());
        assertThat(units.getValue().videoSeconds()).isEqualByComparingTo(new BigDecimal("8"));
        assertThat(units.getValue().videoResolution()).isEqualTo("1280x720");
    }

    @Test
    void theDownloadIsStreamedAndHashedForTheRecord() throws Exception {
        start();
        when(provider.getVideo("sora-2", "vid_123")).thenReturn(VideoJob.builder()
                .id("vid_123").status("completed").seconds("8").size("1280x720").build());
        byte[] video = {1, 2, 3, 4, 5};
        doAnswer(inv -> {
            VideoContentSink sink = inv.getArgument(3);
            OutputStream out = sink.open("video/mp4", video.length);
            out.write(video);
            out.flush();
            return null;
        }).when(provider).downloadVideo(eq("sora-2"), eq("vid_123"), eq("video"), any());

        MvcResult result = mockMvc.perform(get("/v1/videos/" + JOB_ID + "/content")
                        )
                .andExpect(status().isOk())
                .andExpect(content().contentType("video/mp4"))
                .andExpect(content().bytes(video))
                .andReturn();

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_VIDEOS);
        assertThat(audit).containsEntry("operation", "content").containsEntry("variant", "video")
                .containsEntry("bytes", 5L)
                .containsEntry("content_sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(video)));
        verify(chatExecutionService, times(1)).persistVideoUsage(any(), any(), any(), any());
    }

    @Test
    void anUnknownVariantIsRefused() throws Exception {
        start();
        mockMvc.perform(get("/v1/videos/" + JOB_ID + "/content").param("variant", "audio")
                        )
                .andExpect(status().isBadRequest());
    }

    @Test
    void aDeletedJobIsGone() throws Exception {
        start();
        when(provider.deleteVideo("sora-2", "vid_123")).thenReturn(VideoJob.builder().id("vid_123").deleted(true).build());

        mockMvc.perform(delete("/v1/videos/" + JOB_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
        mockMvc.perform(get("/v1/videos/" + JOB_ID))
                .andExpect(status().isNotFound());
    }

    @Test
    void theStartingImageIsCheckedAndHashed() throws Exception {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0};
        MvcResult result = mockMvc.perform(multipart("/v1/videos")
                        .file(new MockMultipartFile("input_reference", "start.png", "image/png", png))
                        .param("prompt", "the bicycle rolls away")
                        
                        .requestAttr("gateway.provider", "openai"))
                .andExpect(status().isOk())
                .andReturn();

        ArgumentCaptor<VideoRequest> sent = ArgumentCaptor.forClass(VideoRequest.class);
        verify(dispatcher).createVideo(sent.capture());
        assertThat(sent.getValue().getModel()).isEqualTo(VideosController.DEFAULT_MODEL);
        assertThat(sent.getValue().getInputReference().contentType()).isEqualTo("image/png");
        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_VIDEOS);
        assertThat(audit).containsEntry("input_reference_sha256",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png)));
    }

    @Test
    void aStartingFileThatIsNotAnImageIsRefused() throws Exception {
        mockMvc.perform(multipart("/v1/videos")
                        .file(new MockMultipartFile("input_reference", "x.png", "image/png", "not an image".getBytes()))
                        .param("prompt", "go")
                        )
                .andExpect(status().isBadRequest());
        verify(dispatcher, never()).createVideo(any());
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
    void aJobPlansTheSecondsAndSizeItAsksFor_beforeTheChecksRun() throws Exception {
        recordWhatWasPlanned();

        start();

        assertThat(planned().videoSeconds()).isEqualByComparingTo("8");
        assertThat(planned().videoResolution()).isEqualTo("1280x720");
    }

    @Test
    void aJobThatNamesNoLengthPlansTheProvidersDefaultLength() throws Exception {
        recordWhatWasPlanned();

        mockMvc.perform(post("/v1/videos")
                        .requestAttr("gateway.provider", "openai")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"sora-2\",\"prompt\":\"a red bicycle\"}"))
                .andExpect(status().isOk());

        assertThat(planned().videoSeconds()).isEqualByComparingTo("4");
    }

    @Test
    void aLengthThatIsNotAPositiveNumberPlansNothing() {
        assertThat(VideosController.planned(VideoRequest.builder().model("sora-2").seconds("0").build()).isEmpty())
                .isTrue();
        assertThat(VideosController.planned(VideoRequest.builder().model("sora-2").seconds("soon").build()).isEmpty())
                .isTrue();
    }
}
