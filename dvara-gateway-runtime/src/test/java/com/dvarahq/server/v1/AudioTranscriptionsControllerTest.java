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
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.TranscriptionRequest;
import com.dvarahq.core.model.TranscriptionResponse;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AudioTranscriptionsController.class)
@Import(TestMetricsConfig.class)
class AudioTranscriptionsControllerTest {

    private static final byte[] WAV = AudioFilesTest.wav(64_000);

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
        when(chatExecutionService.governOutputText(any(), any(), any())).thenAnswer(inv -> inv.getArgument(1));
    }

    private static MockMultipartFile file(byte[] bytes, String name) {
        return new MockMultipartFile("file", name, "audio/wav", bytes);
    }

    @Test
    void aTranscriptionIsGoverned_meteredInTheSecondsTheProviderReported_andHashedForTheRecord() throws Exception {
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder()
                .text("The quick brown fox.").language("english").durationSeconds(new BigDecimal("8.47")).build());

        MvcResult result = mockMvc.perform(multipart("/v1/audio/transcriptions")
                        .file(file(WAV, "call.wav"))
                        .param("model", "whisper-1")
                        .param("prompt", "Names: Ana, Bo.")
                        .param("language", "en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("The quick brown fox."))
                .andReturn();

        ArgumentCaptor<ChatRequest> governed = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(governed.capture(), any(), any(), any());
        assertThat(governed.getValue().getMessages()).singleElement()
                .satisfies(m -> assertThat(m.textContent()).isEqualTo("Names: Ana, Bo."));

        ArgumentCaptor<TranscriptionRequest> sent = ArgumentCaptor.forClass(TranscriptionRequest.class);
        verify(dispatcher).transcribe(sent.capture());
        assertThat(sent.getValue().getAudio().contentType()).isEqualTo("audio/wav");
        assertThat(sent.getValue().getAudio().bytes()).isEqualTo(WAV);
        assertThat(sent.getValue().getLanguage()).isEqualTo("en");

        ArgumentCaptor<ChatResponse.Usage> usage = ArgumentCaptor.forClass(ChatResponse.Usage.class);
        verify(chatExecutionService).persistTranscriptionUsage(any(), any(), usage.capture());
        assertThat(usage.getValue().getUnits().audioSeconds()).isEqualByComparingTo("8.47");
        assertThat(usage.getValue().getTotalTokens()).isZero();
        verify(rateLimiter, never()).reconcileTokens(any(), anyInt(), anyInt(), anyLong());

        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_AUDIO);
        assertThat(audit).containsEntry("model", "whisper-1").containsEntry("language", "english")
                .containsEntry("audio_sha256", sha256(WAV)).containsEntry("audio_seconds_source", "provider")
                .containsEntry("media_type", "audio/wav");
        assertThat(audit.get("audio_seconds")).isEqualTo(new BigDecimal("8.47"));
        assertThat(audit.toString()).doesNotContain("quick brown fox").doesNotContain("Ana");
    }

    @Test
    void theTranscriptTheCallerGetsIsTheOneTheOutputChecksLeft() throws Exception {
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder()
                .text("Call me on 555-0100, my email is ana@example.com.").build());
        when(chatExecutionService.governOutputText(any(), any(), any()))
                .thenReturn("Call me on [PHONE], my email is [EMAIL].");

        MvcResult result = mockMvc.perform(multipart("/v1/audio/transcriptions")
                        .file(file(WAV, "call.wav")).param("model", "whisper-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("Call me on [PHONE], my email is [EMAIL]."))
                .andReturn();

        verify(chatExecutionService).governOutputText(any(),
                eq("Call me on 555-0100, my email is ana@example.com."), any());
        assertThat(result.getResponse().getContentAsString()).doesNotContain("ana@example.com");
        assertThat(String.valueOf(result.getRequest().getAttribute(AuditResponseFilter.ATTR_AUDIO)))
                .doesNotContain("ana@example.com").doesNotContain("[EMAIL]");
    }

    @Test
    void aTranscriptTheOutputChecksRefuse_refusesTheCall_andNothingIsMetered() throws Exception {
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder().text("secret").build());
        when(chatExecutionService.governOutputText(any(), any(), any()))
                .thenThrow(new GatewayException("GUARDRAIL_BLOCKED", "blocked"));

        mockMvc.perform(multipart("/v1/audio/transcriptions").file(file(WAV, "a.wav")).param("model", "whisper-1"))
                .andExpect(status().is4xxClientError());

        verify(chatExecutionService, never()).persistTranscriptionUsage(any(), any(), any());
        verify(chatExecutionService).releasePriority(any());
    }

    @Test
    void withNoLengthFromTheProvider_aWavIsMeasuredFromItsHeader() throws Exception {
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder().text("Hi.").build());

        MvcResult result = mockMvc.perform(multipart("/v1/audio/transcriptions")
                        .file(file(WAV, "a.wav")).param("model", "mock/whisper"))
                .andExpect(status().isOk()).andReturn();

        ArgumentCaptor<ChatResponse.Usage> usage = ArgumentCaptor.forClass(ChatResponse.Usage.class);
        verify(chatExecutionService).persistTranscriptionUsage(any(), any(), usage.capture());
        assertThat(usage.getValue().getUnits().audioSeconds()).isEqualByComparingTo("2.000");
        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_AUDIO);
        assertThat(audit).containsEntry("audio_seconds_source", "header");
    }

    @Test
    void aLengthNobodyMeasured_isLeftOut_soTheCallIsUnpricedRatherThanFree() throws Exception {
        byte[] ogg = "OggS-and-some-audio".getBytes(StandardCharsets.ISO_8859_1);
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder().text("Hi.").build());

        MvcResult result = mockMvc.perform(multipart("/v1/audio/transcriptions")
                        .file(new MockMultipartFile("file", "a.ogg", "audio/ogg", ogg)).param("model", "whisper-1"))
                .andExpect(status().isOk()).andReturn();

        ArgumentCaptor<ChatResponse.Usage> usage = ArgumentCaptor.forClass(ChatResponse.Usage.class);
        verify(chatExecutionService).persistTranscriptionUsage(any(), any(), usage.capture());
        assertThat(usage.getValue().getUnits()).isNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_AUDIO);
        assertThat(audit).containsEntry("audio_seconds_measured", false).doesNotContainKey("audio_seconds");
    }

    @Test
    void aTokenBilledModelsTokensSettleTheRateLimitReservation() throws Exception {
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder()
                .text("Hello.").usage(new TranscriptionResponse.Usage(14, 45, 59)).build());

        mockMvc.perform(multipart("/v1/audio/transcriptions")
                        .file(file(WAV, "a.wav")).param("model", "gpt-4o-transcribe"))
                .andExpect(status().isOk());

        ArgumentCaptor<ChatResponse.Usage> usage = ArgumentCaptor.forClass(ChatResponse.Usage.class);
        verify(chatExecutionService).persistTranscriptionUsage(any(), any(), usage.capture());
        assertThat(usage.getValue().getTotalTokens()).isEqualTo(59);
        verify(rateLimiter).reconcileTokens(any(), anyInt(), eq(59), anyLong());
    }

    @Test
    void anAudioPartWithNoFileName_isStillTheFile() throws Exception {
        // OpenAI's SDKs send bytes this way; Spring alone would not see the part as a file.
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder().text("hi").build());

        mockMvc.perform(multipart("/v1/audio/transcriptions")
                        .part(new MockPart("file", null, WAV)).param("model", "whisper-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("hi"));

        ArgumentCaptor<TranscriptionRequest> sent = ArgumentCaptor.forClass(TranscriptionRequest.class);
        verify(dispatcher).transcribe(sent.capture());
        assertThat(sent.getValue().getAudio().bytes()).isEqualTo(WAV);
        assertThat(sent.getValue().getAudio().filename()).isNull();
    }

    @Test
    void aFileThatIsNotAudioIsRefusedBeforeAnyCheckOrCall_whateverItsName() throws Exception {
        mockMvc.perform(multipart("/v1/audio/transcriptions")
                        .file(new MockMultipartFile("file", "speech.mp3", "audio/mpeg",
                                "#!/bin/sh\necho not audio".getBytes(StandardCharsets.UTF_8)))
                        .param("model", "whisper-1"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(dispatcher);
        verify(chatExecutionService, never()).prepare(any(), any(), any(), any());
    }

    @Test
    void theTextAndVerboseFormatsAreServed() throws Exception {
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder()
                .text("Hi.").language("english").build());

        mockMvc.perform(multipart("/v1/audio/transcriptions").file(file(WAV, "a.wav"))
                        .param("model", "whisper-1").param("response_format", "text"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/plain"))
                .andExpect(content().string("Hi."));

        mockMvc.perform(multipart("/v1/audio/transcriptions").file(file(WAV, "a.wav"))
                        .param("model", "whisper-1").param("response_format", "verbose_json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task").value("transcribe"))
                .andExpect(jsonPath("$.language").value("english"))
                .andExpect(jsonPath("$.duration").value(2.0))
                .andExpect(jsonPath("$.text").value("Hi."));
    }

    @Test
    void subtitlesStreamingAndBadParametersAreRefusedBeforeAnyCall() throws Exception {
        for (String[] p : List.of(new String[] {"response_format", "srt"}, new String[] {"response_format", "vtt"},
                new String[] {"response_format", "xml"}, new String[] {"stream", "true"},
                new String[] {"temperature", "3"}, new String[] {"language", "english; drop"})) {
            mockMvc.perform(multipart("/v1/audio/transcriptions").file(file(WAV, "a.wav"))
                            .param("model", "whisper-1").param(p[0], p[1]))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(multipart("/v1/audio/transcriptions").file(file(WAV, "a.wav")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(multipart("/v1/audio/transcriptions").param("model", "whisper-1"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(dispatcher);
    }

    @Test
    void whatTheModelIsGuidedByIsTheGovernedPrompt() throws Exception {
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    ChatRequest in = inv.getArgument(0);
                    return new ChatExecutionService.Prepared(in.toBuilder()
                            .messages(List.of(MultimodalMessage.user("Names: [PERSON]")))
                            .build(), FilterContext.builder().build());
                });
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder().text("ok").build());

        mockMvc.perform(multipart("/v1/audio/transcriptions").file(file(WAV, "a.wav"))
                        .param("model", "whisper-1").param("prompt", "Names: Ana Lopez"))
                .andExpect(status().isOk());

        ArgumentCaptor<TranscriptionRequest> sent = ArgumentCaptor.forClass(TranscriptionRequest.class);
        verify(dispatcher).transcribe(sent.capture());
        assertThat(sent.getValue().getPrompt()).isEqualTo("Names: [PERSON]");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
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
    void aTranscriptionPlansTheSecondsInTheFilesHeader_beforeTheChecksRun() throws Exception {
        recordWhatWasPlanned();
        when(chatExecutionService.governOutputText(any(), any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder().text("hi").build());

        mockMvc.perform(multipart("/v1/audio/transcriptions").file(file(WAV, "call.wav")).param("model", "whisper-1"))
                .andExpect(status().isOk());

        assertThat(planned().audioSeconds()).isEqualByComparingTo("2.000");
    }

    @Test
    void aFileWhoseLengthIsNotKnownPlansNothing() throws Exception {
        recordWhatWasPlanned();
        when(chatExecutionService.governOutputText(any(), any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(dispatcher.transcribe(any())).thenReturn(TranscriptionResponse.builder().text("hi").build());

        mockMvc.perform(multipart("/v1/audio/transcriptions")
                        .file(new MockMultipartFile("file", "a.ogg", "audio/ogg", "OggS-not-measured".getBytes()))
                        .param("model", "whisper-1"))
                .andExpect(status().isOk());

        assertThat(plannedAtPrepare.get()).isNull();
    }
}
